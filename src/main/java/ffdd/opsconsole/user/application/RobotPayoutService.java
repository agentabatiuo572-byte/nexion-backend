package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.finance.application.AppWithdrawalService;
import ffdd.opsconsole.auth.application.AppOtpPolicy;
import ffdd.opsconsole.finance.application.AppPayoutAddressService;
import ffdd.opsconsole.finance.application.WithdrawalNetworkPolicy;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.finance.application.AppWithdrawalService.ConfirmedQuote;
import ffdd.opsconsole.finance.hdpay.HttpHdPayPayoutGateway;
import ffdd.opsconsole.finance.hdpay.AllPayPayoutBank;
import ffdd.opsconsole.finance.hdpay.HdPayPayoutReadiness;
import ffdd.opsconsole.finance.hdpay.HdPayGatewayException;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.api.HistorySnapshotId;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** C7 simulated payouts have no write dependency on a real settlement, wallet, or provider. */
@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotPayoutService {
    private static final String BANK = "BANK";
    private static final Set<String> ADDRESS_NETWORKS = Set.of("USDT-BEP20", "USDT-ERC20");
    private static final String APP_ADDRESSES = """
            SELECT d.network,d.account_ciphertext,d.effective_at,
                   COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(o.after_value,'$.createdAt')) AS DATETIME(6)),d.effective_at) AS created_at,
                   COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(o.after_value,'$.changeAllowedAt')) AS DATETIME(6)),d.effective_at) AS change_at
            FROM nx_robot_payout_destination d LEFT JOIN nx_robot_operation o ON o.id=(
                SELECT MAX(m.id) FROM nx_robot_operation m WHERE m.user_id=d.user_id
                  AND m.action='APP_PAYOUT_ADDRESS_CHANGED'
                  AND JSON_UNQUOTE(JSON_EXTRACT(m.after_value,'$.network'))=d.network
                  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(m.after_value,'$.effectiveAt')) AS DATETIME(6))=d.effective_at
            )
            WHERE d.user_id=?
            """;

    private final JdbcTemplate db;
    private final Clock clock;
    private final RobotAccountService accounts;
    private final FinanceSensitiveDataCipher secrets;
    private final AppWithdrawalService withdrawalPolicy;
    private final AppPayoutAddressService addressPolicy;
    private final RobotAppOtpService otp;
    private final AdminIdempotencyService commands;
    private final WithdrawalNetworkPolicy networks;
    private final PlatformConfigFacade config;
    private final ObjectMapper json;
    private final HdPayPayoutReadiness payoutReadiness;

    public Map<String, Object> bankOptions() {
        boolean userSelected = payoutReadiness.userSelectedBank();
        return Map.of("banks", userSelected ? AllPayPayoutBank.OPTIONS : List.of(), "bankCodeRequired", userSelected);
    }

    public Map<String, Object> destinations(long userId) {
        requireAccount(userId);
        List<Destination> entries = db.query("""
                SELECT d.network,d.account_ciphertext,d.name_ciphertext,d.effective_at,d.bank_code,
                    EXISTS(SELECT 1 FROM nx_robot_withdrawal w
                           WHERE w.user_id=d.user_id AND w.network=d.network AND w.status='REVIEWING') AS in_use
                FROM nx_robot_payout_destination d WHERE d.user_id=? ORDER BY d.network
                """, (row, index) -> new Destination(row.getString(1), row.getString(2), row.getString(3),
                row.getTimestamp(4), row.getString(5), row.getBoolean(6)), userId);
        List<Map<String, Object>> addresses = new ArrayList<>();
        Map<String, Object> bank = null;
        for (Destination entry : entries) {
            String associatedData = destinationKey(userId, entry.network());
            String account = secrets.decrypt(entry.account(), associatedData);
            if (BANK.equals(entry.network())) {
                bank = ffdd.opsconsole.finance.application.BankWithdrawalService.map(
                        "accountName", secrets.decrypt(entry.name(), associatedData + ":name"),
                        "accountNo", account, "effectiveAt", accounts.at(entry.at()), "inUse", entry.inUse(),
                        "bankCode", entry.bankCode(), "bankName", AllPayPayoutBank.nameOf(entry.bankCode()));
            } else {
                addresses.add(Map.of("network", entry.network(), "address", account,
                        "effectiveAt", accounts.at(entry.at()), "inUse", entry.inUse()));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("addresses", addresses);
        result.put("bankCard", bank);
        result.putAll(bankOptions());
        return result;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> prebindAddress(long userId, String network, String rawAddress, String note, String key) {
        note = RobotAccountService.optional(note, 200);
        String address = rawAddress == null ? "" : rawAddress.trim();
        if (network == null || !ADDRESS_NETWORKS.contains(network) || !address.matches("0x[0-9a-fA-F]{40}")) {
            throw invalidDestination();
        }
        accounts.lockAccount(userId);
        requireUnused(userId, network);
        Map<String, String> before = payoutLogValues(userId, network);
        save(userId, network, address, null);
        accounts.record(userId, "PAYOUT_ADDRESS", before, Map.of("network", network, "address", address), note, key);
        return destinations(userId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> prebindBank(long userId, String rawName, String rawNumber, String bankCode, String note, String key) {
        note = RobotAccountService.optional(note, 200);
        accounts.lockAccount(userId);
        Map<String, String> before = payoutLogValues(userId, BANK);
        bindBank(userId, rawName, rawNumber, bankCode);
        accounts.record(userId, "PAYOUT_BANK_CARD", before, payoutLogValues(userId, BANK), note, key);
        return destinations(userId);
    }

    private Map<String, String> payoutLogValues(long userId, String network) {
        var existing = db.query("""
                SELECT account_ciphertext,name_ciphertext,bank_code FROM nx_robot_payout_destination
                WHERE user_id=? AND network=?
                """, (rs, index) -> {
            String key = destinationKey(userId, network);
            String account = secrets.decrypt(rs.getString(1), key);
            if (BANK.equals(network)) return bankLogValues(secrets.decrypt(rs.getString(2), key + ":name"), account, rs.getString(3));
            return Map.of("network", network, "address", account);
        }, userId, network);
        return existing.isEmpty() ? null : existing.get(0);
    }

    private static Map<String, String> bankLogValues(String accountName, String accountNo, String bankCode) {
        return Map.of("accountName", accountName, "accountNoTail", accountNo.substring(accountNo.length() - 4),
                "bankCode", bankCode);
    }

    void bindBank(long userId, String rawName, String rawNumber, String bankCode) {
        boolean userSelected = payoutReadiness.userSelectedBank();
        String accountName = userSelected ? AllPayPayoutBank.normalizeHolder(rawName) : rawName == null ? "" : rawName.trim();
        if (userSelected) {
            AllPayPayoutBank.requireCode(bankCode);
            if (!AllPayPayoutBank.validHolder(accountName)) throw invalidDestination();
        } else if (bankCode != null && !bankCode.isEmpty()) {
            throw new BizException(422, "BANK_CODE_MUST_BE_EMPTY");
        }
        String accountNo = rawNumber == null ? "" : rawNumber.trim();
        try {
            HttpHdPayPayoutGateway.account(accountNo);
            HttpHdPayPayoutGateway.holder(accountName);
        } catch (HdPayGatewayException invalid) {
            throw invalidDestination();
        }
        accounts.lockAccount(userId);
        requireUnused(userId, BANK);
        save(userId, BANK, accountNo, accountName, Timestamp.valueOf(LocalDateTime.now(clock)),
                userSelected ? bankCode : "");
    }

    public Map<String, Object> appPolicy() {
        return withdrawalPolicy.robotPolicy();
    }

    @Transactional
    public ApiResult<Map<String, Object>> sendAddressOtp(long userId, String sessionId) {
        accounts.lockActiveAccount(userId);
        String phone = db.queryForObject("SELECT phone FROM nx_robot_account WHERE id=?", String.class, userId);
        if (phone == null) throw new BizException(422, "PAYOUT_ADDRESS_PHONE_INVALID");
        Instant now = clock.instant();
        if (otp.issuedSince(userId, "ADDR", now.minusSeconds(60)) > 0) {
            throw new BizException(429, "PAYOUT_ADDRESS_OTP_COOLDOWN");
        }
        var calendar = BusinessCalendar.legacy();
        if (otp.issuedSince(userId, "ADDR", calendar.startOf(calendar.dateAt(now))) >= 10) {
            throw new BizException(429, "PAYOUT_ADDRESS_OTP_DAILY_LIMIT");
        }
        String challenge = "PAYOUT-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        otp.issue(userId, "ADDR", sessionId, challenge, now.plusSeconds(300));
        return ApiResult.ok(Map.of("challengeNo", challenge, "expiresInSeconds", 300, "source", "server",
                "sourceEnvironment", "PRODUCTION", "runId", "", "serverCanonical", true));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public ApiResult<Map<String, Object>> changeOwnAddress(long userId, String sessionId,
            AppPayoutAddressService.SaveRequest request, String key) {
        if (request == null) throw new BizException(422, "PAYOUT_ADDRESS_REQUEST_REQUIRED");
        String network = request.network() == null ? "" : request.network().trim().toUpperCase(Locale.ROOT);
        if (!ADDRESS_NETWORKS.contains(network)) throw new BizException(422, "PAYOUT_ADDRESS_NETWORK_INVALID");
        String address = request.address() == null ? "" : request.address().trim();
        if (!address.matches("0x[0-9a-fA-F]{40}")) throw new BizException(422, "PAYOUT_ADDRESS_FORMAT_INVALID");
        String challenge = request.challengeNo() == null ? "" : request.challengeNo().trim().toUpperCase(Locale.ROOT);
        String code = request.code() == null ? "" : request.code().trim();
        if (!challenge.matches("PAYOUT-[A-F0-9]{32}") || !code.matches("[0-9]{6}")) {
            throw new BizException(422, "PAYOUT_ADDRESS_OTP_INVALID");
        }
        String fingerprint = secrets.robotCommandFingerprint("payout-address|" + sessionId + "|" + network + "|"
                + address + "|" + challenge + "|" + code);
        String receiptContext = "robot-address-command:" + userId + ":" + fingerprint;
        var receipt = commands.executeRetained("ROBOT_ADDRESS:" + userId, key, fingerprint, ApiResult.class, () -> {
            var result = changeOwnAddressOnce(userId, sessionId, network, address, challenge, code, key.trim());
            if (result.getCode() != 0) return ApiResult.fail(result.getCode(), result.getMessage());
            try {
                return ApiResult.ok(secrets.encrypt(json.writeValueAsString(result.getData()), receiptContext));
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("Robot address receipt serialization failed", failure);
            }
        });
        if (receipt.getCode() != 0) return ApiResult.fail(receipt.getCode(), receipt.getMessage());
        try {
            return ApiResult.ok(json.readValue(secrets.decrypt((String) receipt.getData(), receiptContext),
                    new TypeReference<Map<String, Object>>() {}));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Robot address receipt deserialization failed", failure);
        }
    }

    private ApiResult<Map<String, Object>> changeOwnAddressOnce(long userId, String sessionId, String network,
            String address, String challenge, String code, String key) {
        networks.requireSimulatedEnabledForWrite(network);
        accounts.lockActiveAccount(userId);
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_withdrawal WHERE user_id=? AND status='REVIEWING')
                """, Boolean.class, userId))) {
            return ApiResult.fail(409, "PAYOUT_ADDRESS_CHANGE_BLOCKED_BY_WITHDRAWAL");
        }
        var current = db.query(APP_ADDRESSES + " AND d.network=?", this::addressRow, userId, network)
                .stream().findFirst().orElse(null);
        var now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
        if (current != null && current.changeAllowedAt().toLocalDateTime().isAfter(now)) {
            return ApiResult.fail(409, "PAYOUT_ADDRESS_CHANGE_COOLDOWN");
        }
        var protection = addressPolicy.addressPolicy();
        if (!otp.verify(userId, "ADDR", sessionId, challenge, code, AppOtpPolicy.securityVerifyAttempts(config))) {
            return ApiResult.fail(422, "PAYOUT_ADDRESS_OTP_INVALID");
        }
        if (current != null && address.equalsIgnoreCase(secrets.decrypt(current.ciphertext(), destinationKey(userId, network)))) {
            return ApiResult.ok(appAddress(userId, current));
        }
        Timestamp createdAt = current == null ? Timestamp.valueOf(now) : current.createdAt();
        Timestamp effectiveAt = Timestamp.valueOf(now.plusHours(protection.get("effectiveDelayHours")));
        Timestamp changeAt = Timestamp.valueOf(now.plusDays(protection.get("changeCooldownDays")));
        String ciphertext = save(userId, network, address, null, effectiveAt);
        // The destination table predates App changes. Keep the timing facts alongside the encrypted log values.
        String previous = current == null ? null : current.ciphertext();
        db.update("""
                INSERT INTO nx_robot_operation(user_id,actor,action,before_value,after_value,command_key)
                VALUES (?,?,'APP_PAYOUT_ADDRESS_CHANGED',
                        IF(? IS NULL,NULL,JSON_OBJECT('network',?,'addressCiphertext',?)),
                        JSON_OBJECT('network',?,'addressCiphertext',?,'effectiveAt',?,'createdAt',?,'changeAllowedAt',?),?)
                """, userId, "user:" + userId, previous, network, previous, network, ciphertext,
                effectiveAt.toString(), createdAt.toString(), changeAt.toString(), key);
        return ApiResult.ok(appAddress(userId, new AppAddress(network, ciphertext, effectiveAt, createdAt, changeAt)));
    }

    private AppAddress addressRow(ResultSet row, int index) throws SQLException {
        return new AppAddress(row.getString("network"), row.getString("account_ciphertext"),
                row.getTimestamp("effective_at"), row.getTimestamp("created_at"), row.getTimestamp("change_at"));
    }

    private Map<String, Object> appAddress(long userId, AppAddress row) {
        String address = secrets.decrypt(row.ciphertext(), destinationKey(userId, row.network()));
        return Map.ofEntries(Map.entry("network", row.network()), Map.entry("address", address), Map.entry("status", "ACTIVE"),
                Map.entry("effectiveAt", accounts.at(row.effectiveAt())), Map.entry("createdAt", accounts.at(row.createdAt())),
                Map.entry("nextChangeAllowedAt", accounts.at(row.changeAllowedAt())),
                Map.entry("changePending", row.effectiveAt().toLocalDateTime().isAfter(LocalDateTime.now(clock))),
                Map.entry("source", "server"), Map.entry("sourceEnvironment", "PRODUCTION"), Map.entry("runId", ""),
                Map.entry("serverCanonical", true));
    }

    public Map<String, Object> appAddresses(long userId) {
        Map<String, Object> view = new LinkedHashMap<>();
        var addresses = db.query(APP_ADDRESSES + " AND d.network<>'BANK' ORDER BY d.network", this::addressRow, userId)
                .stream().map(row -> appAddress(userId, row)).toList();
        view.put("addresses", addresses);
        view.put("serverCanonical", true);
        view.put("serverNowEpochMs", clock.millis());
        view.putAll(addressPolicy.addressPolicy());
        view.put("inFlightWithdrawalBlocked", true);
        view.put("source", "server");
        view.put("sourceEnvironment", "PRODUCTION");
        view.put("runId", "");
        return view;
    }

    public Map<String, Object> appEligibility(long userId, BigDecimal amount, String chain, String address,
                                              String policyVersion, Boolean feeOffset) {
        Quote quote = quote(userId, amount, chain, address, policyVersion, Boolean.TRUE.equals(feeOffset));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("canSubmit", quote.allowed());
        view.put("maxWithdrawableUsdt", quote.max());
        view.put("route", "manual");
        view.put("riskReasons", quote.allowed() ? List.of() : List.of(quote.blocker()));
        view.put("fastLaneApplied", false);
        view.put("waivedGates", List.of());
        view.put("dailyLimitReached", false);
        view.put("dailyCountResetAt", VietnamBusinessPeriod.storageBoundary(
                VietnamBusinessPeriod.dateAt(clock.instant()).plusDays(1)).atZone(clock.getZone()).toInstant().toEpochMilli());
        view.put("complianceReviewRequired", false);
        view.put("complianceHoldApplies", false);
        view.put("complianceHoldDays", 0);
        view.put("configVersion", quote.version());
        if (feeOffset != null) view.put("quote", quote.fees().quote().amounts());
        return view;
    }

    @Transactional
    public Map<String, Object> appSubmit(long userId, BigDecimal amount, String chain, String address,
                                          String version, boolean feeOffset, String key, ConfirmedQuote confirmation) {
        accounts.lockActiveAccount(userId);
        key = requireKey(key);
        if (abandoned(userId, key)) throw new BizException(409, "WITHDRAWAL_ATTEMPT_ABANDONED");
        String fingerprint = fingerprint(amount, chain, address, version, feeOffset, confirmation);
        var existing = db.query("SELECT withdrawal_no,request_hash FROM nx_robot_withdrawal WHERE user_id=? AND request_key=?",
                (rs, i) -> Map.of("no", rs.getString(1), "hash", rs.getString(2)), userId, key);
        if (!existing.isEmpty()) {
            var row = existing.get(0);
            if (!fingerprint.equals(row.get("hash"))) throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
            return appWithdrawal(userId, row.get("no"));
        }
        Quote quote = quote(userId, amount, chain, address, version, feeOffset);
        if (!quote.allowed()) throw new BizException(422, quote.blocker());
        ConfirmedQuote current = quote.fees().quote();
        if (confirmation == null || !equalQuote(confirmation, current)) {
            throw new BizException(409, "WITHDRAWAL_QUOTE_CHANGED") {
                @Override public Object errorData() {
                    return Map.of("policyVersion", quote.version(), "quote", current.amounts());
                }
            };
        }
        String no = "RW-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        accounts.reserveWithdrawal(userId, no, amount, current.nexBurned());
        db.update("""
                INSERT INTO nx_robot_withdrawal(withdrawal_no,user_id,network,account_ciphertext,amount_usdt,
                  fee_usdt,fee_uvt,network_fee,net_receive,use_nex_fee_offset,policy_version,request_key,request_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, no, userId, quote.network(), quote.ciphertext(), amount, quote.fees().actualFee(),
                current.nexBurned(), current.networkFee(), current.netReceive(), feeOffset, quote.version(), key, fingerprint);
        return appWithdrawal(userId, no);
    }

    public Map<String, Object> appDetail(long userId, String no) {
        return Map.of("withdrawal", appWithdrawal(userId, no), "source", "nx_withdrawal_order",
                "sourceEnvironment", "PRODUCTION");
    }

    private Map<String, Object> appWithdrawal(long userId, String no) {
        var rows = db.query("""
                SELECT * FROM nx_robot_withdrawal WHERE user_id=? AND withdrawal_no=?
                """, this::appView, userId, no);
        if (rows.isEmpty()) throw new BizException(404, "WITHDRAWAL_NOT_FOUND");
        return rows.get(0);
    }

    public Map<String, Object> appOrders(long userId, int pageNum, int pageSize, String snapshot) {
        RobotAccountService.checkPage(pageNum, pageSize);
        long boundary = HistorySnapshotId.resolve(snapshot, () -> db.queryForObject(
                "SELECT COALESCE(MAX(id),0) FROM nx_robot_withdrawal WHERE user_id=?", Long.class, userId));
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_withdrawal WHERE user_id=? AND id<=?",
                Long.class, userId, boundary);
        var rows = db.query("""
                SELECT * FROM nx_robot_withdrawal WHERE user_id=? AND id<=? ORDER BY id DESC LIMIT ? OFFSET ?
                """, this::appView, userId, boundary, pageSize, (pageNum - 1L) * pageSize);
        return Map.of("withdrawals", rows, "page", Map.of("total", total, "pageNum", pageNum, "pageSize", pageSize,
                "snapshotId", Long.toString(boundary)), "source", "nx_withdrawal_order", "sourceEnvironment", "PRODUCTION");
    }

    public Map<String, Object> appAttempt(long userId, String key) {
        key = requireKey(key);
        var rows = db.query("SELECT withdrawal_no FROM nx_robot_withdrawal WHERE user_id=? AND request_key=?",
                (rs, index) -> rs.getString(1), userId, key);
        if (rows.isEmpty()) return abandoned(userId, key)
                ? Map.of("state", "REJECTED", "reasonCode", 409, "reason", "WITHDRAWAL_ATTEMPT_ABANDONED", "canRetrySameKey", false)
                : Map.of("state", "NOT_SEEN", "canRetrySameKey", true);
        String no = rows.get(0);
        return Map.of("state", "COMMITTED", "withdrawalNo", no,
                "withdrawal", appWithdrawal(userId, no), "canRetrySameKey", false);
    }

    @Transactional
    public Map<String, Object> appAbandon(long userId, String key) {
        accounts.lockAccount(userId);
        key = requireKey(key);
        var attempt = appAttempt(userId, key);
        if ("COMMITTED".equals(attempt.get("state"))) return attempt;
        db.update("INSERT IGNORE INTO nx_robot_withdrawal_abandoned(user_id,request_key) VALUES (?,?)", userId, key);
        return Map.of("state", "ABANDONED", "canRetrySameKey", false);
    }

    private boolean abandoned(long userId, String key) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_withdrawal_abandoned WHERE user_id=? AND request_key=?)
                """, Boolean.class, userId, key);
    }

    private Quote quote(long userId, BigDecimal requested, String rawNetwork, String address, String version, boolean useFees) {
        String network = rawNetwork == null ? "" : rawNetwork.trim().toUpperCase(Locale.ROOT);
        if (!ADDRESS_NETWORKS.contains(network)) throw new BizException(422, "WITHDRAWAL_CHAIN_INVALID");
        if (requested == null || requested.signum() <= 0 || requested.precision() - requested.scale() > 12
                || requested.stripTrailingZeros().scale() > 6) throw new BizException(422, "WITHDRAWAL_AMOUNT_INVALID");
        Map<String, Object> policy = appPolicy();
        String currentVersion = (String) policy.get("policyVersion");
        if (!currentVersion.equals(version)) throw new BizException(409, "WITHDRAWAL_POLICY_VERSION_MISMATCH");
        var balances = db.queryForMap("SELECT usdt,uvt FROM nx_robot_wallet WHERE user_id=?", userId);
        BigDecimal available = (BigDecimal) balances.get("usdt");
        BigDecimal maximum = available.multiply((BigDecimal) policy.get("balanceMaxRatio")).setScale(6, RoundingMode.DOWN);
        var configs = (Map<?, ?>) policy.get("networkConfirmFeeUsd");
        var fees = AppWithdrawalService.feeBreakdown(requested,
                (BigDecimal) configs.get(network.substring(5).toLowerCase(Locale.ROOT)),
                (BigDecimal) policy.get("nexFeeOffsetRate"), (BigDecimal) balances.get("uvt"), useFees);
        var addresses = db.query("""
                SELECT account_ciphertext FROM nx_robot_payout_destination
                WHERE user_id=? AND network=? AND effective_at<=?
                """, (rs, i) -> rs.getString(1), userId, network, Timestamp.valueOf(LocalDateTime.now(clock)));
        String ciphertext = addresses.isEmpty() ? null : addresses.get(0);
        String blocker = null;
        if (!Boolean.TRUE.equals(policy.get("withdrawalEnabled")) || !((List<?>) policy.get("enabledNetworks")).contains(network)) {
            blocker = "WITHDRAWAL_NETWORK_UNAVAILABLE";
        } else if (ciphertext == null) {
            blocker = "PAYOUT_ADDRESS_REQUIRED";
        } else if (address == null || !address.trim().equalsIgnoreCase(secrets.decrypt(ciphertext, destinationKey(userId, network)))) {
            blocker = "PAYOUT_ADDRESS_MISMATCH";
        } else if (requested.compareTo((BigDecimal) policy.get("minAmount")) < 0 || requested.compareTo(maximum) > 0
                || fees.quote().netReceive().signum() <= 0) {
            blocker = "WITHDRAWAL_AMOUNT_INVALID";
        }
        return new Quote(network, currentVersion, ciphertext, maximum, fees, blocker);
    }

    private Map<String, Object> appView(ResultSet rs, int index) throws SQLException {
        long user = rs.getLong("user_id");
        String network = rs.getString("network");
        String status = rs.getString("status");
        boolean bank = BANK.equals(network);
        String recipient = secrets.decrypt(rs.getString("account_ciphertext"), destinationKey(user, network));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("withdrawalNo", rs.getString("withdrawal_no"));
        view.put("chain", bank ? "BANK-VND" : network);
        view.put("targetAddress", bank ? "****" + recipient.substring(recipient.length() - 4) : recipient);
        view.put("amount", rs.getBigDecimal("amount_usdt"));
        view.put("fee", rs.getBigDecimal("fee_usdt"));
        view.put("actualFee", rs.getBigDecimal("fee_usdt"));
        view.put("netReceive", rs.getBigDecimal("net_receive"));
        BigDecimal fee = bank ? rs.getBigDecimal("fee_usdt") : rs.getBigDecimal("network_fee");
        view.put("networkFee", fee);
        view.put("networkConfirmUsd", fee);
        view.put("grossFee", fee);
        view.put("penaltyFee", BigDecimal.ZERO);
        view.put("feeWaived", fee == null ? null : fee.subtract(rs.getBigDecimal("fee_usdt")));
        view.put("useNexFeeOffset", rs.getBoolean("use_nex_fee_offset"));
        view.put("nexBurned", rs.getBigDecimal("fee_uvt"));
        view.put("status", switch (status) {
            case "ARRIVED" -> "CONFIRMED";
            case "RETURNED" -> "REFUNDED";
            default -> "REVIEW_PENDING";
        });
        view.put("riskRoute", "manual");
        view.put("policyVersion", rs.getString("policy_version"));
        view.put("idSource", "server");
        view.put("payoutAttemptNo", 1);
        view.put("createdAt", accounts.at(rs.getTimestamp("submitted_at")));
        Timestamp finished = rs.getTimestamp("finished_at");
        view.put("confirmedAt", "ARRIVED".equals(status) && finished != null ? accounts.at(finished) : null);
        if ("RETURNED".equals(status) && finished != null) {
            view.put("usdtRefunded", rs.getBigDecimal("amount_usdt"));
            view.put("nexRefunded", rs.getBigDecimal("fee_uvt"));
            view.put("nexRefundedAt", accounts.at(finished));
            view.put("payoutRefundHistory", List.of(Map.of("payoutAttemptNo", 1, "usdtRefunded", rs.getBigDecimal("amount_usdt"),
                    "nexRefunded", rs.getBigDecimal("fee_uvt"), "refundedAt", accounts.at(finished))));
        }
        return view;
    }

    private static boolean equalQuote(ConfirmedQuote submitted, ConfirmedQuote expected) {
        return equalMoney(submitted.networkFee(), expected.networkFee())
                && equalMoney(submitted.nexBurned(), expected.nexBurned())
                && equalMoney(submitted.netReceive(), expected.netReceive());
    }

    private static boolean equalMoney(BigDecimal a, BigDecimal b) {
        return a != null && a.compareTo(b) == 0;
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        return key.trim();
    }

    private static String fingerprint(Object... values) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(java.util.Arrays.deepToString(values).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private record Quote(String network, String version, String ciphertext, BigDecimal max,
                         AppWithdrawalService.FeeBreakdown fees, String blocker) {
        boolean allowed() { return blocker == null; }
    }

    public PageResult<Map<String, Object>> withdrawals(Long userId, int pageNum, int pageSize) {
        RobotAccountService.checkPage(pageNum, pageSize);
        if (userId != null) requireAccount(userId);
        String condition = userId == null ? " WHERE w.status='REVIEWING'" : " WHERE w.user_id=?";
        Object[] target = userId == null ? new Object[0] : new Object[]{userId};
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_withdrawal w" + condition, Long.class, target);
        List<Object> params = new ArrayList<>();
        if (userId != null) params.add(userId);
        params.add(pageSize);
        params.add((pageNum - 1L) * pageSize);
        List<Map<String, Object>> result = db.query("""
                SELECT w.*,r.nickname,COALESCE(q.bank_code,'') AS bank_code
                FROM nx_robot_withdrawal w JOIN nx_robot_account r ON r.id=w.user_id
                LEFT JOIN nx_robot_bank_quote q ON q.withdrawal_no=w.withdrawal_no AND q.user_id=w.user_id
                """ + condition + " ORDER BY w.id DESC LIMIT ? OFFSET ?", this::withdrawal, params.toArray());
        return new PageResult<>(total, pageNum, pageSize, result);
    }

    public long pendingCount() {
        return db.queryForObject("SELECT COUNT(*) FROM nx_robot_withdrawal WHERE status='REVIEWING'", Long.class);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> decide(String withdrawalNo, boolean arrive, String note, String key) {
        note = RobotAccountService.optional(note, 200);
        if (withdrawalNo == null || !withdrawalNo.matches("[A-Za-z0-9_-]{1,80}")) {
            throw new BizException(404, "ROBOT_NOT_FOUND");
        }
        List<Long> ids = db.query("SELECT user_id FROM nx_robot_withdrawal WHERE withdrawal_no=?",
                (row, index) -> row.getLong(1), withdrawalNo);
        if (ids.isEmpty()) throw new BizException(404, "ROBOT_NOT_FOUND");
        long userId = ids.get(0);
        accounts.lockAccount(userId);
        var row = db.queryForMap("""
                SELECT status,amount_usdt,fee_uvt FROM nx_robot_withdrawal
                WHERE withdrawal_no=? AND user_id=? FOR UPDATE
                """, withdrawalNo, userId);
        if (!"REVIEWING".equals(row.get("status"))) throw new BizException(409, "ROBOT_PENDING_ALREADY_DECIDED");
        if (arrive && payoutReadiness.userSelectedBank()) {
            var quotes = db.queryForList("""
                    SELECT q.bank_code AS snapshot_bank, d.bank_code AS binding_bank
                    FROM nx_robot_bank_quote q
                    LEFT JOIN nx_robot_payout_destination d ON d.user_id=q.user_id AND d.network='BANK'
                        AND d.account_ciphertext=q.account_ciphertext AND d.name_ciphertext=q.name_ciphertext
                    WHERE q.withdrawal_no=? AND q.user_id=?
                    """, withdrawalNo, userId);
            if (!quotes.isEmpty()) {
                var quote = quotes.get(0);
                if ("".equals(quote.get("snapshot_bank"))) {
                    String bankCode = (String) quote.get("binding_bank");
                    if (!AllPayPayoutBank.supported(bankCode)) throw new BizException(409, "BANK_CODE_MISSING");
                    db.update("UPDATE nx_robot_bank_quote SET bank_code=? WHERE withdrawal_no=? AND user_id=?",
                            bankCode, withdrawalNo, userId);
                }
            }
        }
        if (!arrive) {
            accounts.returnWithdrawal(userId, withdrawalNo, (java.math.BigDecimal) row.get("amount_usdt"),
                    (java.math.BigDecimal) row.get("fee_uvt"));
        }
        String next = arrive ? "ARRIVED" : "RETURNED";
        db.update("UPDATE nx_robot_withdrawal SET status=?,finished_at=? WHERE withdrawal_no=? AND user_id=?",
                next, Timestamp.valueOf(LocalDateTime.now(clock)), withdrawalNo, userId);
        accounts.record(userId, arrive ? "WITHDRAWAL_ARRIVE" : "WITHDRAWAL_RETURN", Map.of("status", "REVIEWING"),
                Map.of("status", next, "withdrawalNo", withdrawalNo), note, key);
        return db.queryForObject("""
                SELECT w.*,r.nickname,COALESCE(q.bank_code,'') AS bank_code
                FROM nx_robot_withdrawal w JOIN nx_robot_account r ON r.id=w.user_id
                LEFT JOIN nx_robot_bank_quote q ON q.withdrawal_no=w.withdrawal_no AND q.user_id=w.user_id
                WHERE w.withdrawal_no=? AND w.user_id=?
                """, this::withdrawal, withdrawalNo, userId);
    }

    private Map<String, Object> withdrawal(ResultSet row, int index) throws SQLException {
        long userId = row.getLong("user_id");
        String network = row.getString("network");
        boolean bank = BANK.equals(network);
        String associatedData = destinationKey(userId, network);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("withdrawalNo", row.getString("withdrawal_no"));
        result.put("userId", Long.toString(userId));
        result.put("userNo", "U" + userId);
        result.put("nickname", row.getString("nickname"));
        result.put("rail", bank ? BANK : "USDT");
        if (bank) {
            String bankCode = row.getString("bank_code");
            result.put("bankCode", bankCode);
            result.put("bankName", AllPayPayoutBank.nameOf(bankCode));
            result.put("accountName", secrets.decrypt(row.getString("name_ciphertext"), associatedData + ":name"));
            result.put("accountNo", secrets.decrypt(row.getString("account_ciphertext"), associatedData));
        } else {
            result.put("network", network);
            result.put("address", secrets.decrypt(row.getString("account_ciphertext"), associatedData));
        }
        result.put("amountUsdt", RobotAccountService.decimal(row.getBigDecimal("amount_usdt")));
        result.put("feeUsdt", RobotAccountService.decimal(row.getBigDecimal("fee_usdt")));
        result.put("feeUvt", RobotAccountService.decimal(row.getBigDecimal("fee_uvt")));
        result.put("status", row.getString("status"));
        result.put("submittedAt", accounts.at(row.getTimestamp("submitted_at")));
        Timestamp finished = row.getTimestamp("finished_at");
        result.put("finishedAt", finished == null ? null : accounts.at(finished));
        return result;
    }

    private void requireAccount(long userId) {
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, userId)) {
            throw new BizException(404, "ROBOT_NOT_FOUND");
        }
    }

    private void requireUnused(long userId, String network) {
        if (db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_withdrawal
                              WHERE user_id=? AND network=? AND status='REVIEWING')
                """, Boolean.class, userId, network)) {
            throw new BizException(409, "ROBOT_PAYOUT_ACCOUNT_IN_USE");
        }
    }

    private void save(long userId, String network, String value, String name) {
        save(userId, network, value, name, Timestamp.valueOf(LocalDateTime.now(clock)));
    }

    private String save(long userId, String network, String value, String name, Timestamp effectiveAt) {
        return save(userId, network, value, name, effectiveAt, "");
    }

    private String save(long userId, String network, String value, String name, Timestamp effectiveAt, String bankCode) {
        String associatedData = destinationKey(userId, network);
        String ciphertext = secrets.encrypt(value, associatedData);
        db.update("""
                INSERT INTO nx_robot_payout_destination(user_id,network,account_ciphertext,name_ciphertext,effective_at,bank_code)
                VALUES (?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE account_ciphertext=VALUES(account_ciphertext),
                  name_ciphertext=VALUES(name_ciphertext), effective_at=VALUES(effective_at),bank_code=VALUES(bank_code)
                """, userId, network, ciphertext, name == null ? null : secrets.encrypt(name, associatedData + ":name"),
                effectiveAt, bankCode);
        return ciphertext;
    }

    static String destinationKey(long userId, String network) {
        return "robot-payout:" + userId + ":" + network;
    }

    private static BizException invalidDestination() {
        return new BizException(422, "ROBOT_PAYOUT_ACCOUNT_INVALID");
    }

    private record Destination(String network, String account, String name, Timestamp at, String bankCode, boolean inUse) {}
    private record AppAddress(String network, String ciphertext, Timestamp effectiveAt, Timestamp createdAt,
                              Timestamp changeAllowedAt) {}
}
