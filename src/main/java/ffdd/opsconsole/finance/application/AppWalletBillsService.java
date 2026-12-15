package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.mapper.AppWalletBillsMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.config.DateTimeFormatConfig;
import ffdd.opsconsole.shared.exception.BizException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppWalletBillsService {
    private static final Set<String> PRODUCTION_PROFILES = Set.of("dev", "prod");
    private static final Set<String> ISOLATED_PROFILES = Set.of("test");
    private static final int MAX_CURSOR_LENGTH = 128;
    /** 课程身份白名单形状,与 OpsI18nLearningService.COURSE_ID_PATTERN 同源。 */
    private static final java.util.regex.Pattern COURSE_ID = java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9-]{2,80}$");
    private static final java.util.regex.Pattern COURSE_VERSION = java.util.regex.Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$");
    private static final LocalDateTime MYSQL_DATETIME_MIN = LocalDateTime.of(1000, 1, 1, 0, 0);
    private static final LocalDateTime MYSQL_DATETIME_MAX = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000);
    private final AppWalletBillsMapper mapper;
    private final Environment environment;
    private final Clock clock;

    /** Retains the focused test and legacy construction contract. */
    public AppWalletBillsService(AppWalletBillsMapper mapper, Environment environment) {
        this(mapper, environment, Clock.system(DateTimeFormatConfig.BUSINESS_ZONE));
    }

    @Autowired
    public AppWalletBillsService(AppWalletBillsMapper mapper, Environment environment, Clock clock) {
        this.mapper = mapper;
        this.environment = environment;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> list(Long userId, int page, int pageSize) {
        return list(userId, page, pageSize, null, null, null, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> list(Long userId, int page, int pageSize,
                                                String asset, String direction, String category, String cursor) {
        requireProductionUser(userId);
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new BizException(400, "WALLET_BILLS_PAGE_INVALID");
        }
        BillFilter filter = filter(asset, direction, category);
        if (cursor == null) return offsetPage(userId, page, pageSize, filter);
        return cursorPage(userId, page, pageSize, filter, cursor);
    }

    /** Compatibility overload for callers using the original bounded ledger contract. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> list(Long userId) {
        requireProductionUser(userId);
        List<Map<String, Object>> bills = billRows(userId, mapper.rows(userId, 200));
        Map<String, Object> result = base();
        result.put("bills", bills);
        result.put("nextCursor", null);
        return ApiResult.ok(result);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Map<String, Object>> summary(Long userId) {
        AppWalletBillsMapper.UserScope scope = requireProductionUser(userId);
        // The initial scoped InnoDB read establishes the REPEATABLE_READ snapshot. Its DB UTC timestamp is the
        // conservative client watermark, so a concurrent later ledger insert cannot be marked as already read.
        Instant snapshotAsOf = scope.snapshotAt() == null
                ? clock.instant() : scope.snapshotAt().toInstant(java.time.ZoneOffset.UTC);
        // R-1: today / this month by the business calendar; bounds are stored (Beijing) timestamps.
        var calendar = ffdd.opsconsole.shared.config.BusinessCalendar.legacy();
        java.time.LocalDate businessToday = calendar.dateAt(snapshotAsOf);
        LocalDateTime dayStart = calendar.storageStart(businessToday);
        LocalDateTime nextDay = calendar.storageStart(businessToday.plusDays(1));
        LocalDateTime monthStart = calendar.storageStart(YearMonth.from(businessToday));
        LocalDateTime nextMonth = calendar.storageStart(YearMonth.from(businessToday).plusMonths(1));
        AppWalletBillsMapper.SummaryRow summary = mapper.summary(userId, dayStart, nextDay, monthStart, nextMonth);
        if (summary == null) summary = new AppWalletBillsMapper.SummaryRow(null, null, null, null, null, null);

        Map<String, Object> result = base();
        // D-16: the zone the today / this-month totals were cut in.
        result.put("timeZone", calendar.zoneAt(snapshotAsOf).getId());
        result.put("asOf", snapshotAsOf.toString());
        result.put("rewardsUsdt", nonNegative(summary.rewardsUsdt()));
        result.put("rewardsNex", nonNegative(summary.rewardsNex()));
        result.put("latestRewardAt", apiInstant(summary.latestRewardAt()));
        result.put("todayNexEarn", signed(summary.todayNexEarn()));
        result.put("pendingNex", nonNegative(summary.pendingNex()));
        result.put("settledRewardsNex", nonNegative(summary.settledRewardsNex()));
        result.put("withdrawalOffsetNexSpent", nonNegative(summary.withdrawalOffsetNexSpent()));
        result.put("monthBillCount", Math.max(0L, summary.monthBillCount() == null ? 0L : summary.monthBillCount()));
        result.put("recentNexBills", mapper.recentNexRows(userId, 10).stream().map(this::bill).toList());
        return ApiResult.ok(result);
    }

    private ApiResult<Map<String, Object>> offsetPage(Long userId, int page, int pageSize, BillFilter filter) {
        int offset;
        try {
            offset = Math.multiplyExact(page - 1, pageSize);
        } catch (ArithmeticException exception) {
            throw new BizException(400, "WALLET_BILLS_PAGE_INVALID");
        }
        long total = filter.empty() ? mapper.count(userId) : mapper.countFiltered(userId, filter.asset(), filter.direction(), filter.category());
        List<AppWalletBillsMapper.LedgerRow> rows = filter.empty()
                ? mapper.rows(userId, pageSize, offset)
                : mapper.rowsFiltered(userId, pageSize, offset,
                        filter.asset(), filter.direction(), filter.category());
        Map<String, Object> result = base();
        result.put("bills", billRows(userId, rows));
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("total", total);
        boolean hasMore = (long) page * pageSize < total;
        if (hasMore && page == Integer.MAX_VALUE) throw new BizException(400, "WALLET_BILLS_PAGE_INVALID");
        result.put("nextPage", hasMore ? page + 1 : null);
        result.put("nextCursor", null);
        return ApiResult.ok(result);
    }

    private ApiResult<Map<String, Object>> cursorPage(Long userId, int page, int pageSize, BillFilter filter, String cursor) {
        Cursor boundary = decodeCursor(cursor);
        List<AppWalletBillsMapper.LedgerRow> fetched = mapper.rowsAfter(userId, pageSize + 1,
                filter.asset(), filter.direction(), filter.category(), boundary.createdAt(), boundary.id());
        boolean hasMore = fetched.size() > pageSize;
        List<AppWalletBillsMapper.LedgerRow> pageRows = hasMore ? fetched.subList(0, pageSize) : fetched;
        long total = filter.empty() ? mapper.count(userId) : mapper.countFiltered(userId, filter.asset(), filter.direction(), filter.category());
        Map<String, Object> result = base();
        result.put("bills", billRows(userId, pageRows));
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("total", total);
        if (hasMore && page == Integer.MAX_VALUE) throw new BizException(400, "WALLET_BILLS_PAGE_INVALID");
        result.put("nextPage", hasMore ? page + 1 : null);
        result.put("nextCursor", hasMore && !pageRows.isEmpty() ? encodeCursor(pageRows.get(pageRows.size() - 1)) : null);
        return ApiResult.ok(result);
    }

    private BillFilter filter(String asset, String direction, String category) {
        String normalizedAsset = allowed(asset, Set.of("USDT", "UVT"), "WALLET_BILLS_FILTER_INVALID");
        String normalizedDirection = allowed(direction, Set.of("IN", "OUT"), "WALLET_BILLS_FILTER_INVALID");
        String normalizedCategory = allowed(category, Set.of("REWARD"), "WALLET_BILLS_FILTER_INVALID");
        return new BillFilter(normalizedAsset, normalizedDirection, normalizedCategory);
    }

    private String allowed(String value, Set<String> allowed, String error) {
        if (value == null) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() || !allowed.contains(normalized)) throw new BizException(400, error);
        return normalized;
    }

    private Cursor decodeCursor(String value) {
        if ("start".equals(value)) return new Cursor(null, null);
        if (value == null || value.isBlank() || value.length() > MAX_CURSOR_LENGTH) {
            throw new BizException(400, "WALLET_BILLS_CURSOR_INVALID");
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|", -1);
            if (parts.length != 3 || !"v1".equals(parts[0])) throw new IllegalArgumentException();
            long id = Long.parseLong(parts[2]);
            if (id <= 0) throw new IllegalArgumentException();
            LocalDateTime createdAt = LocalDateTime.parse(parts[1], DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            if (createdAt.isBefore(MYSQL_DATETIME_MIN) || createdAt.isAfter(MYSQL_DATETIME_MAX)) {
                throw new IllegalArgumentException();
            }
            return new Cursor(createdAt, id);
        } catch (RuntimeException exception) {
            throw new BizException(400, "WALLET_BILLS_CURSOR_INVALID");
        }
    }

    private String encodeCursor(AppWalletBillsMapper.LedgerRow row) {
        if (row == null || row.createdAt() == null || row.id() == null || row.id() <= 0) {
            throw new BizException(500, "WALLET_LEDGER_ROW_INVALID");
        }
        String raw = "v1|" + row.createdAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + "|" + row.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private AppWalletBillsMapper.UserScope requireProductionUser(Long userId) {
        if (userId == null || userId <= 0) throw new BizException(403, "USER_AUTH_REQUIRED");
        Set<String> profiles = Arrays.stream(environment.getActiveProfiles())
                .map(String::trim).map(String::toLowerCase).filter(value -> !value.isBlank())
                .collect(Collectors.toSet());
        boolean production = profiles.isEmpty()
                || (profiles.size() == 1 && PRODUCTION_PROFILES.contains(profiles.iterator().next()));
        boolean development = false;
        boolean isolated = profiles.size() == 1 && ISOLATED_PROFILES.contains(profiles.iterator().next());
        if (isolated) throw new BizException(409, "WALLET_PRODUCTION_BILLS_FORBIDDEN");
        if (!production && !development) throw new BizException(503, "WALLET_PROFILE_INVALID");
        AppWalletBillsMapper.UserScope user = mapper.userScope(userId);
        if (user == null || user.sandbox() == null) throw new BizException(403, "WALLET_USER_REQUIRED");
        if (production && user.sandbox() != 0) throw new BizException(403, "WALLET_PRODUCTION_USER_REQUIRED");
        return user;
    }

    private Map<String, Object> base() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "server");
        result.put("sourceEnvironment", "PRODUCTION");
        return result;
    }

    private List<Map<String, Object>> billRows(long userId, List<AppWalletBillsMapper.LedgerRow> rows) {
        var ids = rows.stream().filter(this::chainTopup).map(AppWalletBillsMapper.LedgerRow::id).toList();
        var deposits = ids.isEmpty() ? Map.<Long, List<AppWalletBillsMapper.DepositDetail>>of()
                : mapper.depositDetails(userId, ids).stream()
                    .collect(Collectors.groupingBy(AppWalletBillsMapper.DepositDetail::ledgerId));
        var commissionLedgerIds = rows.stream()
                .filter(row -> "USDT".equals(row.asset()) && "TEAM_COMMISSION".equals(row.bizType()))
                .map(AppWalletBillsMapper.LedgerRow::id).toList();
        var salaryLedgerIds = commissionLedgerIds.isEmpty() ? Set.<Long>of()
                : Set.copyOf(mapper.salaryLedgerIds(userId, commissionLedgerIds));
        var refundIntentNos = rows.stream().filter(row -> "PURCHASE_PAYMENT_REFUND".equals(row.bizType()))
                .map(AppWalletBillsMapper.LedgerRow::bizNo).toList();
        var refundOrders = refundIntentNos.isEmpty() ? Map.<String, String>of()
                : mapper.purchaseRefundOrders(userId, refundIntentNos).stream().collect(Collectors.toMap(
                        AppWalletBillsMapper.PurchaseRefundOrder::intentNo, AppWalletBillsMapper.PurchaseRefundOrder::orderNo));
        var unresolvedWithdrawalIds = rows.stream().filter(this::needsWithdrawalAttemptLookup)
                .map(AppWalletBillsMapper.LedgerRow::id).toList();
        var knownWithdrawalAttempts = unresolvedWithdrawalIds.isEmpty() ? Map.<Long, Integer>of()
                : mapper.withdrawalBillAttempts(userId, unresolvedWithdrawalIds).stream().collect(Collectors.toMap(
                        AppWalletBillsMapper.WithdrawalBillAttempt::ledgerId,
                        AppWalletBillsMapper.WithdrawalBillAttempt::payoutAttemptNo));
        return rows.stream().map(row -> {
            var item = bill(row);
            Integer attempt = knownWithdrawalAttempts.getOrDefault(row.id(), withdrawalAttempt(row));
            if (attempt != null) item.put("payoutAttemptNo", attempt);
            if (salaryLedgerIds.contains(row.id())) item.put("presentationCode", "vrankSalary");
            if (refundOrders.containsKey(row.bizNo())) item.put("publicReference", refundOrders.get(row.bizNo()));
            if (chainTopup(row)) {
                var matches = deposits.getOrDefault(row.id(), List.of());
                var deposit = matches.size() == 1 ? matches.get(0) : null;
                item.put("deposit", deposit == null ? null : Map.of(
                        "network", "60".equals(deposit.chainId()) ? "ERC20" : "BEP20",
                        "txHash", deposit.txid(), "grossAmountUsdt", deposit.grossAmount().toPlainString(),
                        "feeUsdt", deposit.feeAmount().toPlainString(),
                        "creditedUsdt", deposit.netAmount().toPlainString()));
            }
            return item;
        }).toList();
    }

    private boolean needsWithdrawalAttemptLookup(AppWalletBillsMapper.LedgerRow row) {
        return "WITHDRAW_REFUND".equals(row.bizType()) || "WITHDRAW_FEE_OFFSET_REFUND".equals(row.bizType())
                || (componentSuffix(row.bizType()) != null && withdrawalAttempt(row) == null);
    }

    private String componentSuffix(String type) {
        if (type == null) return null;
        return switch (type) {
            case "WITHDRAW_NET_PRINCIPAL" -> ":USDT:PRINCIPAL";
            case "WITHDRAW_NETWORK_FEE" -> ":USDT:NETWORK_FEE";
            case "WITHDRAW_PENALTY_FEE" -> ":USDT:PENALTY_FEE";
            case "WITHDRAW_BANK_FEE" -> ":USDT:BANK_FEE";
            case "WITHDRAW_FEE_OFFSET" -> ":NEX:OFFSET";
            case "WITHDRAW_PAYOUT_REFUND" -> ":PAYOUT:USDT:REFUND";
            case "WITHDRAW_PAYOUT_NEX_REFUND" -> ":PAYOUT:NEX:REFUND";
            default -> null;
        };
    }

    private Integer withdrawalAttempt(AppWalletBillsMapper.LedgerRow row) {
        String key = row.bizNo();
        if (key == null || key.isBlank() || row.bizType() == null) return null;
        String suffix = componentSuffix(row.bizType());
        if (suffix != null) return componentAttempt(key, suffix);
        return switch (row.bizType()) {
            case "WITHDRAW", "WITHDRAWAL", "WITHDRAWAL_DEBIT", "WITHDRAWAL_RELEASE",
                 "WITHDRAW_RESERVE", "WITHDRAW_PAYOUT" -> 1;
            default -> null;
        };
    }

    private Integer componentAttempt(String key, String suffix) {
        if (!key.endsWith(suffix) || key.length() == suffix.length()) return null;
        String base = key.substring(0, key.length() - suffix.length());
        return base.contains(":R") ? null : Integer.valueOf(1);
    }

    private boolean chainTopup(AppWalletBillsMapper.LedgerRow row) {
        return "CHAIN_TOPUP".equals(row.bizType()) && "USDT".equals(row.asset()) && "IN".equals(row.direction());
    }

    private Map<String, Object> bill(AppWalletBillsMapper.LedgerRow row) {
        if (row == null || row.id() == null || row.createdAt() == null) {
            throw new BizException(500, "WALLET_LEDGER_ROW_INVALID");
        }
        Map<String, Object> item = new LinkedHashMap<>();
        String billNo = billNo(row.id());
        item.put("id", billNo);
        if (SupportPurchaseRefundFundSource.BUSINESS_TYPE.equals(row.bizType())) item.put("billNo", billNo);
        String category = category(row.bizType(), row.direction());
        item.put("bizNo", row.bizNo()); // retained for an older App API client; new clients use publicReference.
        item.put("bizType", row.bizType());
        item.put("category", category);
        item.put("presentationCode", presentationCode(row.bizType(), row.bizNo(), category));
        item.put("publicReference", publicReference(row.bizType(), row.bizNo()));
        item.put("asset", row.asset());
        item.put("direction", row.direction());
        BigDecimal amount = nonNegative(row.amount());
        BigDecimal balanceAfter = signed(row.balanceAfter());
        item.put("amount", amount);
        item.put("balanceAfter", balanceAfter);
        item.put("amountExact", amount.toPlainString());
        item.put("balanceAfterExact", balanceAfter.toPlainString());
        item.put("status", apiStatus(row.status()));
        if (row.holdState() != null) item.put("holdState", row.holdState());
        item.put("remark", row.remark());
        item.put("createdAt", apiInstant(row.createdAt()));
        return item;
    }

    private String category(String bizType, String direction) {
        String value = bizType == null ? "" : bizType.toUpperCase(Locale.ROOT);
        String normalizedDirection = direction == null ? "" : direction.toUpperCase(Locale.ROOT);
        if ("ORDER_REFUND".equals(value.trim()) || "PURCHASE_PAYMENT_REFUND".equals(value.trim())) return "refund";
        if ("TRIAL_CHARGE".equals(value)) return "purchase";
        if ("TRIAL_BONUS".equals(value) || "DAILY_CHECK_IN".equals(value) || "REFERRAL_REWARD".equals(value)) return "bonus";
        if (value.matches(".*(DEPOSIT|TOPUP|RECHARGE).*$")) return "topup";
        // These credits return locked principal to the wallet; they are not external payouts.
        if ("IN".equals(normalizedDirection) && ("STAKING_EARLY_WITHDRAW".equals(value)
                || "REPURCHASE_EARLY_WITHDRAW".equals(value))) return "unstake";
        if ("VRANK_REWARD_PAYOUT_REVERSED".equals(value)) return "clawback";
        if (value.matches(".*(WITHDRAW|PAYOUT).*$")) return "withdraw";
        if (value.matches(".*(REFERRAL|COMMISSION|UNILEVEL|BINARY|LEADERSHIP).*$")) return "refer";
        if (value.matches(".*(STAKE|STAKING).*$")) return "IN".equals(normalizedDirection) ? "unstake" : "stake";
        if (value.matches(".*(EXCHANGE|SWAP).*$")) return "swap";
        if (value.matches(".*(ACHIEVEMENT|MILESTONE|QUEST).*$")) return "achievement";
        if (value.matches(".*(REWARD|BONUS).*$")) return "bonus";
        if (value.matches(".*(PURCHASE|ORDER|REPURCHASE|GENESIS|TRADE_IN).*$")) return "IN".equals(normalizedDirection) ? "earn" : "purchase";
        if (value.matches(".*(EARN|RELEASE|TASK|TRIAL).*$")) return "earn";
        return "other";
    }

    public static String billNo(long ledgerId) {
        return "WL-" + ledgerId;
    }

    /**
     * This is an App presentation contract, not the immutable ledger remark.
     * Unknown business types deliberately collapse to the honest generic entry.
     */
    private String presentationCode(String bizType, String bizNo, String category) {
        String value = bizType == null ? "" : bizType.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "REFERRAL_REWARD" -> {
                // Only the canonical H8 settlement reference identifies the reward beneficiary.
                if (bizNo != null && bizNo.matches("REF-[A-F0-9]{24}:NEWCOMER")) yield "newcomerReward";
                if (bizNo != null && bizNo.matches("REF-[A-F0-9]{24}:INVITER")) yield "inviterReward";
                yield "referralReward";
            }
            case "COMPUTE_TASK_REWARD" -> "computeTaskReward";
            case "GIFT_CODE_REWARD" -> "giftCodeReward";
            case "DAILY_CHECK_IN" -> "dailyCheckIn";
            case "TRIAL_CHARGE" -> "trialCharge";
            case "TRIAL_BONUS" -> "trialBonus";
            case "QUEST_REWARD" -> bizNo != null && bizNo.matches("QUEST:DAY_ONE:[1-9][0-9]*:DAY_ONE:[0-9]{8}T[0-9]{6}")
                    ? "newcomerTaskReward" : "questReward";
            case "PURCHASE_REWARD" -> "purchaseReward";
            // 课程奖励此前落进通用 bonus 码,三笔同日 +10 UVT 在奖励账本里完全同名
            // 且无来源,用户与客服无法逐笔追溯(zentao #219)。给这一族自己的码位。
            case "LEARNING_REWARD" -> "learningReward";
            case "ORDER_REFUND", "PURCHASE_PAYMENT_REFUND" -> "orderRefund";
            case "WITHDRAW_NET_PRINCIPAL" -> "withdrawPrincipal";
            case "WITHDRAW_NETWORK_FEE" -> "withdrawNetworkFee";
            case "WITHDRAW_PENALTY_FEE" -> "withdrawPenaltyFee";
            case "WITHDRAW_FEE_OFFSET" -> "withdrawFeeOffset";
            case "WITHDRAW_PAYOUT_REFUND" -> "withdrawPayoutRefund";
            case "WITHDRAW_PAYOUT_NEX_REFUND" -> "withdrawPayoutNexRefund";
            case "WITHDRAW_REFUND" -> "withdrawRefund";
            case "WITHDRAW_FEE_OFFSET_REFUND" -> "withdrawFeeOffsetRefund";
            case "VRANK_REWARD_PAYOUT_REVERSED" -> "rewardClawback";
            default -> switch (category) {
                case "earn", "refer", "bonus", "topup", "withdraw", "purchase", "swap", "verification",
                        "stake", "unstake", "clawback", "achievement" -> category;
                default -> "other";
            };
        };
    }

    /** Only public order/deposit/withdrawal identifiers may leave the ledger projection. */
    private String publicReference(String bizType, String bizNo) {
        if (bizNo == null || bizNo.isBlank()) return null;
        String value = bizType == null ? "" : bizType.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            // 课程奖励的 biz_no 形如 LEARN:{userId}:{courseId}:{version}(沙箱多一段 runId)。
            // 逐笔追溯需要的是**课程身份**,不是内部账本主键 —— 只放出 courseId@version
            // (courseId 受 ^[a-z0-9][a-z0-9-]{2,80}$ 约束,不含用户信息)。
            case "LEARNING_REWARD" -> learningCourseReference(bizNo);
            case "ORDER_REFUND" -> bizNo.matches("E4-REFUND-ORD-[0-9A-F]{32}")
                    ? bizNo.substring("E4-REFUND-".length()) : null;
            case "ORDER_PURCHASE", "GENESIS_PURCHASE", "WITHDRAWAL", "WITHDRAW_PAYOUT", "DEPOSIT", "TOPUP", "RECHARGE", "VIETQR_DEPOSIT" -> bizNo;
            case "WITHDRAW_NET_PRINCIPAL" -> withdrawalComponentReference(bizNo, ":USDT:PRINCIPAL");
            case "WITHDRAW_NETWORK_FEE" -> withdrawalComponentReference(bizNo, ":USDT:NETWORK_FEE");
            case "WITHDRAW_PENALTY_FEE" -> withdrawalComponentReference(bizNo, ":USDT:PENALTY_FEE");
            case "WITHDRAW_FEE_OFFSET" -> withdrawalComponentReference(bizNo, ":NEX:OFFSET");
            case "WITHDRAW_PAYOUT_REFUND" -> withdrawalComponentReference(bizNo, ":PAYOUT:USDT:REFUND");
            case "WITHDRAW_PAYOUT_NEX_REFUND" -> withdrawalComponentReference(bizNo, ":PAYOUT:NEX:REFUND");
            case "WITHDRAW_REFUND" -> withdrawalReferenceAfterPrefix(bizNo, "D2-REFUND-");
            case "WITHDRAW_FEE_OFFSET_REFUND" -> withdrawalReferenceAfterPrefix(bizNo, "D2-NEX-REFUND-");
            default -> null;
        };
    }

    private String withdrawalComponentReference(String bizNo, String suffix) {
        if (!bizNo.endsWith(suffix)) return null;
        String reference = bizNo.substring(0, bizNo.length() - suffix.length());
        int roundSeparator = reference.indexOf(":R");
        if (roundSeparator < 0) return validWithdrawalReference(reference);
        return isLaterWithdrawalRound(reference.substring(roundSeparator + 2))
                ? validWithdrawalReference(reference.substring(0, roundSeparator)) : null;
    }

    /**
     * 课程奖励的 biz_no 形如 {@code LEARN:{userId}:{courseId}:{version}}(沙箱再前置一段 runId)。
     * 逐笔追溯需要的是**课程身份**:只放出 {@code courseId@version}。courseId 由
     * {@code ^[a-z0-9][a-z0-9-]{2,80}$} 约束、version 由 {@code ^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$}
     * 约束,都不含用户信息;任何对不上形状的旧行一律不放出(宁缺勿错)。
     */
    private String learningCourseReference(String bizNo) {
        String[] parts = bizNo.split(":", -1);
        if ((parts.length != 4 && parts.length != 5) || !"LEARN".equals(parts[0])) return null;
        int userIndex = parts.length - 3;
        if (parts.length == 5 && parts[1].isBlank()) return null;
        if (!parts[userIndex].matches("[1-9][0-9]*")) return null;
        String courseId = parts[userIndex + 1];
        String version = parts[userIndex + 2];
        if (!COURSE_ID.matcher(courseId).matches() || !COURSE_VERSION.matcher(version).matches()) return null;
        return courseId + "@" + version;
    }

    private String withdrawalReferenceAfterPrefix(String bizNo, String prefix) {
        if (!bizNo.startsWith(prefix)) return null;
        String reference = bizNo.substring(prefix.length());
        if (!reference.startsWith("R")) return validWithdrawalReference(reference);
        int roundSeparator = reference.indexOf('-');
        return roundSeparator > 1 && isLaterWithdrawalRound(reference.substring(1, roundSeparator))
                ? validWithdrawalReference(reference.substring(roundSeparator + 1)) : null;
    }

    private boolean isLaterWithdrawalRound(String value) {
        try {
            int attempt = Integer.parseInt(value);
            return attempt > 1 && Integer.toString(attempt).equals(value);
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    /** AppWithdrawalService writes WD- + 32 upper-case hexadecimal UUID characters. */
    private String validWithdrawalReference(String value) {
        if (value == null || value.length() != 35 || !value.startsWith("WD-")) return null;
        for (int index = 3; index < value.length(); index++) {
            char c = value.charAt(index);
            if (!(c >= '0' && c <= '9') && !(c >= 'A' && c <= 'F')) return null;
        }
        return value;
    }

    private BigDecimal nonNegative(BigDecimal value) {
        return value == null || value.signum() < 0 ? BigDecimal.ZERO : value;
    }

    private BigDecimal signed(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String apiInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(DateTimeFormatConfig.BUSINESS_ZONE).toInstant().toString();
    }

    private String apiStatus(String value) {
        if (value == null || value.isBlank()) throw new BizException(500, "WALLET_LEDGER_STATUS_INVALID");
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "SUCCESS", "POSTED", "COMPLETED", "CONFIRMED" -> "SUCCESS";
            case "PENDING" -> "PENDING";
            case "FAILED", "REJECTED", "CANCELLED" -> "FAILED";
            default -> throw new BizException(500, "WALLET_LEDGER_STATUS_INVALID");
        };
    }

    private record BillFilter(String asset, String direction, String category) {
        boolean empty() { return asset == null && direction == null && category == null; }
    }

    private record Cursor(LocalDateTime createdAt, Long id) { }
}
