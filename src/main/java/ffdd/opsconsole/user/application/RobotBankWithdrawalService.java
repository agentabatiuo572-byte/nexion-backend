package ffdd.opsconsole.user.application;

import ffdd.opsconsole.finance.application.BankWithdrawalPricing;
import ffdd.opsconsole.finance.application.BankWithdrawalService.BindRequest;
import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.finance.application.PayoutVndConfigService;
import ffdd.opsconsole.finance.application.BankWithdrawalService;
import ffdd.opsconsole.finance.hdpay.AllPayPayoutBank;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutReadiness;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.sql.Timestamp;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static ffdd.opsconsole.finance.hdpay.HdPayPayoutDigest.sha;

import static ffdd.opsconsole.finance.application.BankWithdrawalService.map;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotBankWithdrawalService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotQuestService robotQuests;
    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final RobotPayoutService payouts;
    private final PayoutVndConfigService pricing;
    private final FinanceSensitiveDataCipher cipher;
    private final AdminIdempotencyService idempotency;
    private final HdPayPayoutReadiness payoutReadiness;

    @Transactional(readOnly = true)
    public Map<String, Object> config(long userId) {
        Map<String, Object> policy = payouts.appPolicy();
        Map<String, Object> bankPolicy = null;
        String reason = "";
        try {
            var terms = pricing.robotPricing();
            bankPolicy = map("version", terms.get("version"), "minAmountUsd", terms.get("minAmountUsd"),
                    "maxAmountUsd", terms.get("maxAmountUsd"), "feeRatePct", terms.get("feeRatePct"),
                    "feeMinUsd", terms.get("feeMinUsd"), "feeMaxUsd", terms.get("feeMaxUsd"));
        } catch (BizException unavailable) {
            reason = unavailable.getMessage();
        }
        boolean enabled = Boolean.TRUE.equals(policy.get("withdrawalEnabled"));
        if (!enabled && reason.isEmpty()) reason = "WITHDRAWAL_KILL_SWITCH_DISABLED";
        Map<String, Object> intent = intent(userId);
        Recipient card = recipient(userId);
        var limit = policy.get("dailyLimitCount");
        var capacity = map("maxWithdrawableUsdt", capacity(userId, policy), "dailyRemainingCount", limit,
                "dailyLimitCount", limit, "withdrawalEnabled", enabled,
                "dailyCountResetAt", VietnamBusinessPeriod.storageBoundary(
                        VietnamBusinessPeriod.dateAt(clock.instant()).plusDays(1)).atZone(clock.getZone()).toOffsetDateTime());
        boolean userSelected = payoutReadiness.userSelectedBank();
        return map("enabled", reason.isEmpty(), "reason", reason, "currency", "VND",
                "banks", userSelected ? AllPayPayoutBank.OPTIONS : List.of(),
                "bankCodeRequired", userSelected, "bindingOtpRequired", card != null, "payType", "BANKQR",
                "bankSelection", userSelected ? "USER_SELECTED" : "ACCOUNT_ROUTED",
                "bankSelectionNotice", userSelected ? null : "BANK_ACCOUNT_ROUTED_BY_NUMBER",
                "bankRoutingVerified", true, "bankNameSource", userSelected ? "USER_SELECTED" : "NONE",
                "beneficiary", beneficiary(userId, card),
                "policy", bankPolicy, "capacity", capacity, "unresolvedIntent", intent,
                "bindingAllowed", intent == null, "bindingBlockedReason",
                intent == null ? null : "BANK_WITHDRAWAL_UNRESOLVED_INTENT");
    }

    public Map<String, Object> intent(long userId) {
        var rows = db.query("""
                SELECT q.quote_no,q.expires_at,q.withdrawal_no
                FROM nx_robot_bank_quote q LEFT JOIN nx_robot_withdrawal w ON w.withdrawal_no=q.withdrawal_no
                WHERE q.user_id=? AND q.abandoned=0 AND (
                    w.status='REVIEWING' OR (q.withdrawal_no IS NULL AND q.expires_at>?))
                """, (rs, index) -> {
                    String order = rs.getString("withdrawal_no");
                    return map("state", order == null ? "NOT_SUBMITTED" : "COMMITTED", "quoteNo", rs.getString("quote_no"),
                            "expiresAt", accounts.at(rs.getTimestamp("expires_at")), "withdrawalNo", order,
                            "providerState", order == null ? null : "PENDING");
                }, userId, now());
        if (rows.isEmpty()) return null;
        var single = rows.size() == 1 ? rows.get(0) : Map.<String, Object>of("state", "MULTIPLE");
        return map("state", single.get("state"), "quoteNo", single.get("quoteNo"),
                "withdrawalNo", single.get("withdrawalNo"), "intents", rows);
    }

    @Transactional
    public Map<String, Object> sendOtp(long userId) {
        accounts.lockActiveAccount(userId);
        if (recipient(userId) == null) throw new BizException(409, "BANK_CHANGE_OTP_NOT_REQUIRED");
        requireIdle(userId);
        String challenge = "PAYOUT-BANK-" + number();
        db.update("DELETE FROM nx_robot_otp_challenge WHERE user_id=? AND challenge_no LIKE 'PAYOUT-BANK-%'", userId);
        db.update("""
                INSERT INTO nx_robot_otp_challenge(challenge_no,user_id,credential_phone,expires_at)
                SELECT ?,id,phone,? FROM nx_robot_account WHERE id=?
                """, challenge, now().plusMinutes(5), userId);
        return Map.of("challengeNo", challenge, "expiresInSeconds", 300, "retryAfterSeconds", 60);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> bind(long userId, BindRequest request, String key) {
        if (key == null || key.isBlank() || key.length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (request == null) throw new BizException(422, "BANK_CODE_INVALID");
        String detail = userId + "|" + request.account() + "|" + request.holder() + "|" + request.challengeNo()
                + "|" + request.code();
        if (!"".equals(request.bankCode())) detail += "|" + request.bankCode();
        var hash = sha(detail);
        return (ApiResult) idempotency.executeRetained("ROBOT_BANK_BIND:" + userId, key, hash,
                ApiResult.class, () -> bindRecipient(userId, request));
    }

    private ApiResult<Map<String, Object>> bindRecipient(long userId, BindRequest request) {
        accounts.lockActiveAccount(userId);
        boolean userSelected = payoutReadiness.userSelectedBank();
        if (userSelected) {
            AllPayPayoutBank.requireCode(request.bankCode());
        } else {
            if (!"".equals(request.bankCode())) throw new BizException(422, "BANK_CODE_MUST_BE_EMPTY");
            if (!Boolean.TRUE.equals(request.accountRoutingConfirmed()))
                throw new BizException(422, "BANK_ACCOUNT_ROUTING_CONFIRMATION_REQUIRED");
        }
        requireIdle(userId);
        Recipient current = recipient(userId);
        if (current != null) {
            String code = request.code();
            String challenge = request.challengeNo();
            if (code == null || !code.matches("[0-9]{6}") || challenge == null
                    || !challenge.matches("PAYOUT-BANK-[a-f0-9]{32}")) {
                return ApiResult.fail(422, "BANK_CHANGE_OTP_INVALID");
            }
            int updated = db.update("""
                    UPDATE nx_robot_otp_challenge c JOIN nx_robot_account r ON r.id=c.user_id AND r.phone<=>c.credential_phone
                    SET c.attempts=c.attempts+1
                    WHERE c.user_id=? AND c.challenge_no=? AND c.expires_at>? AND c.consumed=0 AND c.attempts<5
                    """, userId, challenge, now());
            if (updated != 1 || !MessageDigest.isEqual(code.getBytes(StandardCharsets.US_ASCII),
                    accounts.fixedOtp(userId).getBytes(StandardCharsets.US_ASCII))) {
                return ApiResult.fail(422, "BANK_CHANGE_OTP_INVALID");
            }
            db.update("UPDATE nx_robot_otp_challenge SET consumed=1 WHERE challenge_no=? AND user_id=?", challenge, userId);
        }
        payouts.bindBank(userId, request.holder(), request.account(), request.bankCode());
        if (robotQuests != null) robotQuests.dayOneFact(userId,
                ffdd.opsconsole.growth.application.H3DayOneBusinessFactContract.CARD_BOUND.eventType(), "bank-card");
        return ApiResult.ok(Map.of("beneficiary", beneficiary(userId, recipient(userId))));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> supplementBank(long userId, String bankCode, String key) {
        return (ApiResult) idempotency.executeRetained("ROBOT_BANK_BENEFICIARY_BANK:" + userId, key,
                sha(bankCode == null ? "missing" : "bank:" + bankCode), ApiResult.class, () -> {
                    accounts.lockActiveAccount(userId);
                    if (!AllPayPayoutBank.supported(bankCode)) return ApiResult.fail(422, "BANK_CODE_INVALID");
                    if (!payoutReadiness.userSelectedBank()) return ApiResult.fail(409, "BANK_SELECTION_NOT_AVAILABLE");
                    Recipient current = recipient(userId);
                    if (current == null) return ApiResult.fail(409, "BANK_BENEFICIARY_REQUIRED");
                    if (!current.bankCode().isEmpty()) return ApiResult.fail(409, "BANK_CODE_ALREADY_SET");
                    if (db.update("""
                            UPDATE nx_robot_payout_destination SET bank_code=?
                            WHERE user_id=? AND network='BANK' AND bank_code=''
                            """, bankCode, userId) != 1) throw new BizException(409, "BANK_BIND_CONFLICT");
                    db.update("""
                            UPDATE nx_robot_bank_quote SET abandoned=1 WHERE user_id=? AND withdrawal_no IS NULL
                                AND bank_code='' AND abandoned=0 AND expires_at>?
                            """, userId, now());
                    accounts.recordBankSupplement(userId, bankCode, key);
                    return ApiResult.ok(Map.of("beneficiary", beneficiary(userId, recipient(userId))));
                });
    }

    @Transactional
    public Map<String, Object> quote(long userId, BigDecimal requested) {
        accounts.lockActiveAccount(userId);
        requireIdle(userId);
        Recipient card = recipient(userId);
        if (card == null) throw new BizException(409, "BANK_BENEFICIARY_REQUIRED");
        boolean userSelected = payoutReadiness.userSelectedBank();
        if (userSelected) {
            if (!AllPayPayoutBank.supported(card.bankCode())) throw new BizException(409, "BANK_CODE_REQUIRED");
            requireAllPayHolder(userId, card);
        }
        Map<String, Object> terms = pricing.robotPricing();
        var price = BankWithdrawalPricing.calculate(requested, terms);
        requireCapacity(userId, price.amount());
        String no = "BQ-" + number();
        db.update("""
                INSERT INTO nx_robot_bank_quote(quote_no,user_id,account_ciphertext,name_ciphertext,amount_usdt,
                    fee_usdt,rate_vnd,amount_vnd,d7_version,expires_at,bank_code)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, no, userId, card.account(), card.holder(), price.amount(), price.fee(), price.rate(), price.vnd(),
                terms.get("version"), now().plusMinutes(Long.parseLong(terms.get("quoteTtlMinWithdraw").toString())),
                card.bankCode());
        return quoteView(userId, requireQuote(userId, no));
    }

    @Transactional
    public Map<String, Object> submit(long userId, String no, String key) {
        accounts.lockActiveAccount(userId);
        if (key == null || key.isBlank() || key.length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        var quote = requireQuote(userId, no);
        var existing = db.query("SELECT quote_no FROM nx_robot_bank_quote WHERE user_id=? AND submit_key=?",
                (rs, index) -> rs.getString(1), userId, key);
        if (!existing.isEmpty() && !no.equals(existing.get(0))) {
            throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
        }
        if (quote.get("withdrawal_no") != null) return order(userId, quote.get("withdrawal_no").toString());
        boolean userSelected = payoutReadiness.userSelectedBank();
        if (userSelected && !AllPayPayoutBank.supported((String) quote.get("bank_code")))
            throw new BizException(409, "BANK_CODE_REQUIRED");
        if (Boolean.TRUE.equals(quote.get("abandoned"))) throw new BizException(409, "BANK_QUOTE_ABANDONED");
        if (!expiresAt(quote).isAfter(now())) throw new BizException(409, "BANK_QUOTE_EXPIRED");
        var terms = pricing.robotPricing();
        var amount = (BigDecimal) quote.get("amount_usdt");
        var price = BankWithdrawalPricing.calculate(amount, terms);
        if (!terms.get("version").toString().equals(quote.get("d7_version").toString())
                || price.rate().compareTo((BigDecimal) quote.get("rate_vnd")) != 0) {
            throw new BizException(409, "BANK_QUOTE_RECONFIRM_REQUIRED");
        }
        Recipient current = recipient(userId);
        if (current == null || !current.account().equals(quote.get("account_ciphertext"))
                || !current.holder().equals(quote.get("name_ciphertext"))
                || (userSelected && !current.bankCode().equals(quote.get("bank_code")))) {
            throw new BizException(409, "BANK_BENEFICIARY_CHANGED");
        }
        if (userSelected) requireAllPayHolder(userId, current);
        requireCapacity(userId, amount);
        String order = "WD-RB" + number().toUpperCase(Locale.ROOT);
        accounts.reserveWithdrawal(userId, order, amount, BigDecimal.ZERO);
        db.update("""
                INSERT INTO nx_robot_withdrawal(withdrawal_no,user_id,network,account_ciphertext,name_ciphertext,
                    amount_usdt,fee_usdt,fee_uvt,net_receive)
                VALUES (?,?,'BANK',?,?,?,?,0,?)
                """, order, userId, current.account(), current.holder(), amount, price.fee(), price.net());
        db.update("UPDATE nx_robot_bank_quote SET withdrawal_no=?,submit_key=? WHERE user_id=? AND quote_no=?",
                order, key, userId, no);
        return order(userId, order);
    }

    @Transactional
    public Map<String, Object> recover(long userId, String no, boolean abandon) {
        accounts.lockAccount(userId);
        var quote = requireQuote(userId, no);
        if (quote.get("withdrawal_no") != null) return order(userId, quote.get("withdrawal_no").toString());
        if (Boolean.TRUE.equals(quote.get("abandoned"))) return Map.of("state", "ABANDONED");
        if (!expiresAt(quote).isAfter(now())) return Map.of("state", "EXPIRED");
        if (!abandon) return Map.of("state", "NOT_SUBMITTED", "quote", quoteView(userId, quote));
        db.update("UPDATE nx_robot_bank_quote SET abandoned=1 WHERE user_id=? AND quote_no=?", userId, no);
        return Map.of("state", "ABANDONED");
    }

    public Map<String, Object> order(long userId, String no) {
        var rows = db.queryForList("""
                SELECT q.*,w.id AS withdrawal_id,w.status,w.finished_at
                FROM nx_robot_bank_quote q JOIN nx_robot_withdrawal w ON w.withdrawal_no=q.withdrawal_no
                WHERE q.user_id=? AND w.user_id=? AND w.withdrawal_no=?
                """, userId, userId, no);
        if (rows.isEmpty()) throw new BizException(404, "BANK_WITHDRAWAL_NOT_FOUND");
        var row = rows.get(0);
        boolean paid = "ARRIVED".equals(row.get("status"));
        boolean returned = "RETURNED".equals(row.get("status"));
        var evidence = map("status", paid ? "paid" : returned ? "refunded" : "unconfirmed",
                "evidenceRef", paid || returned ? "SIM-" + no : null,
                "providerOrderId", paid ? row.get("withdrawal_id").toString() : null, "providerStatus", paid ? 3 : null,
                "checkedAt", paid || returned ? accounts.at(timestamp(row.get("finished_at"))) : null,
                "amountUsdt", paid || returned ? row.get("amount_usdt") : null);
        return map("state", "COMMITTED", "withdrawalNo", no, "bank", quoteView(userId, row),
                "withdrawal", map("withdrawalNo", no, "chain", "BANK-VND",
                        "status", paid ? "CONFIRMED" : returned ? "REFUNDED" : "REVIEW_PENDING"),
                "providerState", paid ? "PAID" : returned ? "FAILED" : "PENDING", "settlementEvidence", evidence);
    }

    private Map<String, Object> requireQuote(long userId, String no) {
        if (no == null || !no.matches("BQ-[a-f0-9]{32}")) throw new BizException(422, "BANK_QUOTE_INVALID");
        var rows = db.queryForList("SELECT * FROM nx_robot_bank_quote WHERE user_id=? AND quote_no=?", userId, no);
        if (rows.isEmpty()) throw new BizException(404, "BANK_QUOTE_NOT_FOUND");
        return rows.get(0);
    }

    private Map<String, Object> quoteView(long userId, Map<String, Object> row) {
        var amount = (BigDecimal) row.get("amount_usdt");
        var fee = (BigDecimal) row.get("fee_usdt");
        String bankCode = (String) row.get("bank_code");
        return map("quoteNo", row.get("quote_no"), "amountUsdt", amount, "feeUsdt", fee, "netUsdt", amount.subtract(fee),
                "rateVnd", row.get("rate_vnd"), "amountVnd", row.get("amount_vnd"), "bankCode", bankCode,
                "bankName", BankWithdrawalService.bankName(bankCode, payoutReadiness.userSelectedBank()), "maskedAccount", mask(userId, row.get("account_ciphertext").toString()),
                "bankRoutingVerified", true, "expiresAt", accounts.at(timestamp(row.get("expires_at"))),
                "d7Version", row.get("d7_version"));
    }

    private Map<String, Object> beneficiary(long userId, Recipient card) {
        if (card == null) return null;
        boolean userSelected = payoutReadiness.userSelectedBank();
        boolean bankRequired = userSelected && !AllPayPayoutBank.supported(card.bankCode());
        return map("bankCode", card.bankCode(), "bankName", BankWithdrawalService.bankName(card.bankCode(), userSelected),
                "bankRoutingVerified", true, "bankRequired", bankRequired,
                "maskedAccount", mask(userId, card.account()), "effectiveAt", card.effectiveAt(),
                "nextChangeAt", card.effectiveAt(), "canWithdraw", !bankRequired);
    }

    private String mask(long userId, String ciphertext) {
        var account = cipher.decrypt(ciphertext, RobotPayoutService.destinationKey(userId, "BANK"));
        return "****" + account.substring(account.length() - 4);
    }

    private void requireAllPayHolder(long userId, Recipient recipient) {
        String holder = cipher.decrypt(recipient.holder(), RobotPayoutService.destinationKey(userId, "BANK"));
        if (!AllPayPayoutBank.validHolder(AllPayPayoutBank.normalizeHolder(holder)))
            throw new BizException(422, "BANK_BENEFICIARY_INVALID");
    }

    private Recipient recipient(long userId) {
        var rows = db.query("""
                SELECT account_ciphertext,name_ciphertext,effective_at,bank_code FROM nx_robot_payout_destination
                WHERE user_id=? AND network='BANK'
                """, (rs, index) -> new Recipient(rs.getString(1), rs.getString(2), accounts.at(rs.getTimestamp(3)), rs.getString(4)), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void requireIdle(long userId) {
        if (intent(userId) != null) throw new BizException(409, "BANK_WITHDRAWAL_UNRESOLVED_INTENT");
    }

    private void requireCapacity(long userId, BigDecimal amount) {
        var policy = payouts.appPolicy();
        if (!Boolean.TRUE.equals(policy.get("withdrawalEnabled"))) throw new BizException(409, "WITHDRAWAL_KILL_SWITCH_DISABLED");
        if (amount.compareTo(capacity(userId, policy)) > 0) throw new BizException(422, "BANK_WITHDRAWAL_AMOUNT_INVALID");
    }

    private BigDecimal capacity(long userId, Map<String, Object> policy) {
        var balance = db.queryForObject("SELECT usdt FROM nx_robot_wallet WHERE user_id=?", BigDecimal.class, userId);
        return balance.multiply((BigDecimal) policy.get("balanceMaxRatio")).setScale(6, RoundingMode.DOWN);
    }

    private static LocalDateTime expiresAt(Map<String, Object> quote) {
        return timestamp(quote.get("expires_at")).toLocalDateTime();
    }

    private static Timestamp timestamp(Object value) {
        return value instanceof LocalDateTime dateTime ? Timestamp.valueOf(dateTime) : (Timestamp) value;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private static String number() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private record Recipient(String account, String holder, String effectiveAt, String bankCode) {}
}
