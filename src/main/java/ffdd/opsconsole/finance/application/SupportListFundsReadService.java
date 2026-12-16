package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.finance.mapper.SupportListFundsMapper;
import ffdd.opsconsole.shared.config.StorageTime;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;

import static ffdd.opsconsole.finance.application.FinanceSupportReadService.decimal;

@ApplicationService
@RequiredArgsConstructor
@Slf4j
public class SupportListFundsReadService {
    private static final String READ_FAILED = "READ_FAILED";
    private static final String HISTORY_UNKNOWN = "HISTORY_SCOPE_UNVERIFIED";
    private static final String STAGE_UNKNOWN = "WITHDRAWAL_STAGE_UNKNOWN";
    private static final String PRINCIPAL_ANOMALY = "WITHDRAWAL_PRINCIPAL_ANOMALY";
    private final SupportListFundsMapper mapper;

    public Map<Long, Map<String, Object>> listFunds(List<Long> ids) {
        return listFunds(ids, false);
    }

    public Map<Long, Map<String, Object>> listFunds(List<Long> ids, boolean profileWallets) {
        return listFunds(ids, profileWallets, false);
    }

    /** The C1 team page holds one repeatable-read transaction from authorization through projection. */
    public Map<Long, Map<String, Object>> c1PageFunds(List<Long> ids) {
        return listFunds(ids, true, true);
    }

    private Map<Long, Map<String, Object>> listFunds(List<Long> ids, boolean profileWallets, boolean c1Page) {
        if (ids.isEmpty()) return Map.of();
        String evaluatedAt = Instant.now().toString();
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        try {
            var accounts = load(ids, profileWallets, c1Page);
            for (Long id : ids) {
                var account = accounts.getOrDefault(id, new Account());
                var usdt = account.currency("USDT");
                var uvt = account.currency("UVT");
                result.put(id, projectList(evaluatedAt, usdt, uvt, false));
            }
        } catch (DataAccessException ex) {
            log.warn("B153 support list funds read failed", ex);
            for (Long id : ids) result.put(id, projectList(null, CurrencyFacts.error(), CurrencyFacts.error(), true));
        }
        return result;
    }

    public Map<String, Object> summary(Long id) {
        return summary(id, false);
    }

    public Map<String, Object> summary(Long id, boolean profileWallets) {
        try {
            var account = load(List.of(id), profileWallets, false).getOrDefault(id, new Account());
            var currencies = new LinkedHashSet<>(List.of("USDT", "UVT"));
            currencies.addAll(new TreeSet<>(account.currencies.keySet()));
            return object("evaluatedAt", Instant.now().toString(),
                    "currencies", currencies.stream().map(asset -> projectCurrency(asset, account.currency(asset))).toList());
        } catch (DataAccessException ex) {
            log.warn("B153 support fund summary read failed", ex);
            return object("evaluatedAt", null, "currencies", List.of(
                    projectCurrency("USDT", CurrencyFacts.error()), projectCurrency("UVT", CurrencyFacts.error())));
        }
    }

    private Map<Long, Account> load(List<Long> ids, boolean profileWallets, boolean c1Page) {
        int offset = StorageTime.offset().getTotalSeconds();
        Map<Long, Account> accounts = new LinkedHashMap<>();
        for (var row : mapper.accounts(ids, offset)) {
            var account = accounts.computeIfAbsent(count(row, "customerId"), unused -> new Account());
            account.withdrawalsObserved = true;
            account.historyKnown = row.get("historyStart") != null;
            account.usdt = decimal(row.get("usdtAvailable"));
            account.uvt = decimal(row.get("uvtAvailable"));
        }
        var sources = c1Page ? mapper.pageSources(ids, offset) : new SupportListFundsMapper.PageSources(true, true);
        if (sources.credits()) {
            for (var row : mapper.credits(ids, offset)) {
                accounts.computeIfAbsent(count(row, "customerId"), unused -> new Account())
                        .currencies.computeIfAbsent((String) row.get("asset"), unused -> new Sources()).credits = row;
            }
        }
        if (sources.withdrawals()) {
            for (var row : mapper.withdrawals(ids, offset)) {
                accounts.computeIfAbsent(count(row, "customerId"), unused -> new Account())
                        .currencies.computeIfAbsent((String) row.get("asset"), unused -> new Sources()).withdrawals = row;
            }
        }
        if (profileWallets) {
            for (var row : mapper.profileWallets(ids)) {
                var account = accounts.computeIfAbsent(count(row, "customerId"), unused -> new Account());
                account.usdt = decimal(row.get("usdtAvailable"));
                account.uvt = decimal(row.get("uvtAvailable"));
            }
        }
        return accounts;
    }

    private static Map<String, Object> projectList(String evaluatedAt, CurrencyFacts usdt, CurrencyFacts uvt, boolean error) {
        Fields fields = new Fields();
        var usdtAvailable = fields.put("usdtAvailable", usdt.available());
        var uvtAvailable = fields.put("uvtAvailable", uvt.available());
        var deposit = object("totalUsdt", fields.put("deposit.totalUsdt", usdt.depositTotal()),
                "count", fields.put("deposit.count", usdt.depositCount()),
                "walletTotalUsdt", usdt.walletDepositTotal().value(),
                "walletCount", usdt.walletDepositCount().value(),
                "directPurchaseTotalUsdt", usdt.directPurchaseTotal().value(),
                "directPurchaseCount", usdt.directPurchaseCount().value());
        var withdrawal = object("principalTotalUsdt", fields.put("withdrawal.principalTotalUsdt", usdt.withdrawalPrincipal()),
                "count", fields.put("withdrawal.count", usdt.withdrawalCount()));
        var unfinished = unfinished(fields, usdt, "principalTotalUsdt");
        return object("status", error ? "ERROR" : "READY", "evaluatedAt", evaluatedAt,
                "usdtAvailable", usdtAvailable, "uvtAvailable", uvtAvailable,
                "deposit", error ? null : deposit, "withdrawal", error ? null : withdrawal, "unfinished", error ? null : unfinished,
                "fieldStatuses", fields.statuses, "reasons", fields.reasons);
    }

    /** Robot wallets have no deposit channel. Only USDT has simulated withdrawals. */
    public static Map<String, Object> robotSummary(Map<String, Object> facts) {
        var usdt = CurrencyFacts.from(true, decimal(facts.get("usdt")), Map.of(), facts);
        var uvt = CurrencyFacts.from(true, decimal(facts.get("uvt")), Map.of(), Map.of());
        return object("evaluatedAt", Instant.now().toString(), "currencies",
                List.of(projectCurrency("USDT", usdt), projectCurrency("UVT", uvt)));
    }

    public static Map<String, Object> robotFlows(Map<String, Object> query, List<Map<String, Object>> rows, long total) {
        return flowPage(query, formatFlows(rows, true), total);
    }

    private static Map<String, Object> projectCurrency(String currency, CurrencyFacts facts) {
        Fields fields = new Fields();
        return object("currency", currency, "available", fields.put("available", facts.available()),
                "deposit", object("total", fields.put("deposit.total", facts.depositTotal()),
                        "count", fields.put("deposit.count", facts.depositCount()),
                        "walletTotal", facts.walletDepositTotal().value(),
                        "walletCount", facts.walletDepositCount().value(),
                        "directPurchaseTotal", facts.directPurchaseTotal().value(),
                        "directPurchaseCount", facts.directPurchaseCount().value()),
                "withdrawal", object("principal", fields.put("withdrawal.principal", facts.withdrawalPrincipal()),
                        "fee", fields.put("withdrawal.fee", facts.withdrawalFee()), "net", fields.put("withdrawal.net", facts.withdrawalNet()),
                        "count", fields.put("withdrawal.count", facts.withdrawalCount())),
                "unfinished", unfinished(fields, facts, "principal"), "fieldStatuses", fields.statuses, "reasons", fields.reasons);
    }

    private static Map<String, Object> unfinished(Fields fields, CurrencyFacts facts, String principalField) {
        return object("count", fields.put("unfinished.count", facts.unfinishedCount()),
                principalField, fields.put("unfinished." + principalField, facts.unfinishedPrincipal()),
                "unknownCount", fields.put("unfinished.unknownCount", facts.unknownCount()),
                "earliest", fields.put("unfinished.earliest", facts.earliest()));
    }

    public Map<String, Object> groupedFlows(Map<String, Object> query) {
        boolean credited = "CREDITED".equals(query.get("group"));
        var rows = credited ? mapper.creditedFlows(query) : mapper.withdrawalFlows(query);
        long total = credited ? mapper.creditedFlowCount(query) : mapper.withdrawalFlowCount(query);
        return flowPage(query, formatFlows(rows, true), total);
    }

    static Map<String, Object> flowPage(Map<String, Object> query, List<Map<String, Object>> rows, long total) {
        var result = object("records", rows, "total", total, "pageNum", query.get("pageNum"), "pageSize", query.get("limit"));
        if (query.get("kind") != null || query.get("group") != null) {
            result.put("kind", query.get("kind"));
            result.put("group", query.get("group"));
            result.put("currency", query.get("currency"));
            result.put("from", utc(query.get("from")));
            result.put("to", utc(query.get("to")));
        }
        return result;
    }

    public void decorateWithdrawals(Long customer, List<Map<String, Object>> rows) {
        var numbers = rows.stream().filter(row -> "WITHDRAWAL".equals(row.get("kind")))
                .map(row -> (String) row.get("bizNo")).toList();
        if (numbers.isEmpty()) return;
        Map<String, Map<String, Object>> evidence = new LinkedHashMap<>();
        try {
            for (var row : mapper.withdrawalDetails(customer, numbers)) evidence.put((String) row.get("bizNo"), row);
        } catch (DataAccessException ex) {
            log.warn("B153 withdrawal stage evidence unavailable", ex);
        }
        for (var row : rows) {
            if (!"WITHDRAWAL".equals(row.get("kind"))) continue;
            var details = evidence.getOrDefault((String) row.get("bizNo"), Map.of());
            row.put("withdrawalStage", details.getOrDefault("withdrawalStage", "UNKNOWN"));
            row.put("payoutMethod", details.getOrDefault("payoutMethod", "VND".equals(row.get("paymentCurrency")) ? "BANK" : "CHAIN"));
            row.put("settledPaymentAmount", decimal(details.get("settledPaymentAmount")));
        }
    }

    static List<Map<String, Object>> formatFlows(List<Map<String, Object>> source, boolean includePaymentCurrency) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var raw : source) {
            var row = new LinkedHashMap<>(raw);
            row.remove("businessId");
            row.remove("rowId");
            row.remove("historyStart");
            // MyBatis omits SQL NULL columns from Map rows.
            if (includePaymentCurrency) row.putIfAbsent("paymentCurrency", null);
            for (String key : List.of("principal", "fee", "net", "paymentAmount")) row.put(key, decimal(row.get(key)));
            for (String key : List.of("createdAt", "completedAt")) row.put(key, utc(row.get(key)));
            if ("WITHDRAWAL".equals(row.get("kind")) && row.containsKey("withdrawalStage")) {
                row.put("settledPaymentAmount", decimal(row.get("settledPaymentAmount")));
            }
            rows.add(row);
        }
        return rows;
    }

    private static final class Account {
        private boolean withdrawalsObserved;
        private boolean historyKnown;
        private String usdt;
        private String uvt;
        private final Map<String, Sources> currencies = new LinkedHashMap<>();

        CurrencyFacts currency(String asset) {
            String balance = switch (asset) { case "USDT" -> usdt; case "UVT" -> uvt; default -> null; };
            if (!withdrawalsObserved) return CurrencyFacts.unobserved(balance);
            var source = currencies.getOrDefault(asset, new Sources());
            return CurrencyFacts.from(historyKnown, balance, source.credits, source.withdrawals);
        }
    }

    private static final class Sources {
        private Map<String, Object> credits = Map.of();
        private Map<String, Object> withdrawals = Map.of();
    }

    private record CurrencyFacts(Field available, Field depositTotal, Field depositCount,
                                 Field walletDepositTotal, Field walletDepositCount,
                                 Field directPurchaseTotal, Field directPurchaseCount,
                                 Field withdrawalPrincipal,
                                 Field withdrawalFee, Field withdrawalNet, Field withdrawalCount, Field unfinishedCount,
                                 Field unfinishedPrincipal, Field unknownCount, Field earliest) {
        static CurrencyFacts error() {
            Field error = new Field(null, "ERROR", READ_FAILED);
            return new CurrencyFacts(error, error, error, error, error, error, error, error, error, error, error, error, error, error, error);
        }

        static CurrencyFacts unobserved(String balance) {
            Field history = field(null, HISTORY_UNKNOWN);
            Field pending = field(null, STAGE_UNKNOWN);
            return new CurrencyFacts(field(balance, balance == null ? "WALLET_SOURCE_MISSING" : null),
                    history, history, history, history, history, history,
                    history, history, history, history, pending, pending, pending, pending);
        }

        static CurrencyFacts from(boolean historyKnown, String balance, Map<String, Object> deposits, Map<String, Object> withdrawals) {
            String depositProblem = !historyKnown ? HISTORY_UNKNOWN
                    : count(deposits, "anomaly") != 0 ? "DEPOSIT_CREDIT_ANOMALY" : null;
            String withdrawalProblem = !historyKnown ? HISTORY_UNKNOWN
                    : count(withdrawals, "sourceUnmatched") != 0 ? "WITHDRAWAL_SOURCE_UNMATCHED"
                    : count(withdrawals, "uncertain") != 0 ? STAGE_UNKNOWN
                    : count(withdrawals, "principalAnomaly") != 0 ? PRINCIPAL_ANOMALY : null;
            String settlementProblem = withdrawalProblem != null ? withdrawalProblem
                    : count(withdrawals, "settlementAnomaly") != 0 ? PRINCIPAL_ANOMALY : null;
            long knownCount = count(withdrawals, "unfinishedCount");
            long unknownCount = count(withdrawals, "unknownCount");
            Field pendingCount;
            Field pendingPrincipal;
            if (count(withdrawals, "unfinishedAnomaly") != 0 || (unknownCount > 0 && knownCount == 0)) {
                String reason = knownCount == 0 ? STAGE_UNKNOWN : PRINCIPAL_ANOMALY;
                pendingCount = field(null, reason);
                pendingPrincipal = field(null, reason);
            } else if (unknownCount > 0) {
                pendingCount = new Field(knownCount, "PARTIAL", STAGE_UNKNOWN);
                pendingPrincipal = new Field(amount(withdrawals, "unfinishedPrincipal"), "PARTIAL", STAGE_UNKNOWN);
            } else {
                pendingCount = field(knownCount, null);
                pendingPrincipal = field(amount(withdrawals, "unfinishedPrincipal"), null);
            }
            var earliest = withdrawals.get("earliestNo") == null ? null : object(
                    "withdrawalNo", withdrawals.get("earliestNo"), "stage", withdrawals.get("earliestStage"),
                    "submittedAt", utc(withdrawals.get("earliestAt")));
            Field earliestField = unknownCount == 0 ? field(earliest, null)
                    : earliest == null ? field(null, STAGE_UNKNOWN) : new Field(earliest, "PARTIAL", STAGE_UNKNOWN);
            boolean splitProvided = deposits.containsKey("walletTotal") || deposits.containsKey("directPurchaseTotal");
            String walletTotal = splitProvided ? amount(deposits, "walletTotal") : amount(deposits, "total");
            long walletCount = splitProvided ? count(deposits, "walletCount") : count(deposits, "creditCount");
            String directTotal = splitProvided ? amount(deposits, "directPurchaseTotal") : decimal(BigDecimal.ZERO);
            long directCount = splitProvided ? count(deposits, "directPurchaseCount") : 0L;
            return new CurrencyFacts(field(balance, balance == null ? "WALLET_SOURCE_MISSING" : null),
                    field(amount(deposits, "total"), depositProblem), field(count(deposits, "creditCount"), depositProblem),
                    field(walletTotal, depositProblem), field(walletCount, depositProblem),
                    field(directTotal, depositProblem), field(directCount, depositProblem),
                    field(amount(withdrawals, "principal"), withdrawalProblem), field(amount(withdrawals, "fee"), settlementProblem),
                    field(amount(withdrawals, "net"), settlementProblem), field(count(withdrawals, "successCount"), withdrawalProblem),
                    pendingCount, pendingPrincipal, field(unknownCount, null), earliestField);
        }
    }

    private record Field(Object value, String status, String reason) {}

    private static Field field(Object value, String reason) {
        return reason == null ? new Field(value, "READY", null) : new Field(null, "UNKNOWN", reason);
    }

    private static final class Fields {
        private final Map<String, String> statuses = new LinkedHashMap<>();
        private final Map<String, String> reasons = new LinkedHashMap<>();
        Object put(String key, Field field) {
            statuses.put(key, field.status());
            if (field.reason() != null) reasons.put(key, field.reason());
            return field.value();
        }
    }

    private static long count(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number value ? value.longValue() : 0;
    }

    private static String amount(Map<String, Object> row, String key) {
        return decimal(row.getOrDefault(key, BigDecimal.ZERO));
    }

    private static String utc(Object raw) {
        LocalDateTime time = raw instanceof Timestamp stamp ? stamp.toLocalDateTime()
                : raw instanceof LocalDateTime value ? value : null;
        return time == null ? null : time.atZone(StorageTime.ZONE).toInstant().toString();
    }

    private static Map<String, Object> object(Object... entries) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        return result;
    }
}
