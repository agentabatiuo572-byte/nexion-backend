package ffdd.opsconsole.market.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.market.application.AppExchangeService.NormalizedSwap;
import ffdd.opsconsole.market.application.AppExchangeService.SwapRequest;
import ffdd.opsconsole.market.mapper.AppExchangeMapper;
import ffdd.opsconsole.market.mapper.AppExchangeMapper.ExchangeRow;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.HistorySnapshotId;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled"}, havingValue = "true")
public class RobotExchangeService {
    private static final String SCOPE = "G2_SWAP";
    private static final String VOLUME = """
            SELECT COALESCE(SUM(CASE WHEN to_asset='USDT' THEN to_amount ELSE from_amount END),0)
            FROM nx_robot_exchange_order WHERE user_id=? AND status='COMPLETED'
            """;
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;
    private final AppExchangeService market;
    private final AppExchangeMapper publicFacts;
    private final Clock clock;
    private final ObjectMapper json;

    @Transactional(readOnly = true)
    public ApiResult<Map<String, Object>> state(long user, int page, int size, String snapshot) {
        return ApiResult.ok(state(user, wallet(user, false), market.caps(false), page, size, snapshot));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> swap(long user, String rawKey, SwapRequest request) {
        var swap = AppExchangeService.normalize(request);
        if (!StringUtils.hasText(rawKey)) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        accounts.lockActiveAccount(user);
        var existing = replay(user, key, swap);
        if (existing != null) return existing;

        Wallet before;
        Quote quote;
        Map<String, Object> caps;
        try {
            before = wallet(user, true);
            if (!market.swapEnabled()) throw new BizException(409, "EXCHANGE_SWAP_PAUSED");
            BigDecimal price = market.requirePrice();
            BigDecimal gross = market.grossUsdt(swap, price);
            // This is the registered country of the robot phone rail. J2 applies independently before the controller.
            boolean blocked = publicFacts.geoBlocked("VN") > 0;
            BigDecimal fee = blocked ? BigDecimal.ZERO : market.swapFee(gross);
            BigDecimal target = swap.toAmount(market.money(gross.subtract(fee)), price);
            quote = new Quote(price, gross, fee, target, blocked);
            BigDecimal resultingTarget = before.amount(swap.toAsset()).add(target);
            if (!blocked && (before.amount(swap.fromAsset()).compareTo(swap.fromAmount()) < 0
                    || target.signum() <= 0 || resultingTarget.precision() - resultingTarget.scale() > 16)) {
                throw new BizException(409, "EXCHANGE_WALLET_INSUFFICIENT_OR_CONFLICT");
            }
            caps = market.caps(false);
        } catch (BizException rejection) {
            var result = ApiResult.<Map<String, Object>>fail(rejection.getCode(), rejection.getMessage());
            commands.record(user, SCOPE, key, swap.retainedFingerprint(), result);
            return result;
        }

        String no = AppExchangeService.exchangeNo();
        LocalDateTime at = LocalDateTime.now(clock);
        String status = quote.blocked() ? "GEO_BLOCKED" : "COMPLETED";
        Wallet after = before;
        if (!quote.blocked()) {
            boolean fromUsdt = "USDT".equals(swap.fromAsset());
            after = fromUsdt ? new Wallet(before.usdt().subtract(swap.fromAmount()), before.uvt().add(quote.toAmount()))
                    : new Wallet(before.usdt().add(quote.toAmount()), before.uvt().subtract(swap.fromAmount()));
            if (db.update("UPDATE nx_robot_wallet SET usdt=?,uvt=? WHERE user_id=?", after.usdt(), after.uvt(), user) != 1) {
                throw new BizException(409, "EXCHANGE_WALLET_INSUFFICIENT_OR_CONFLICT");
            }
            db.update("""
                    INSERT INTO nx_robot_wallet_entry(bill_no,user_id,asset,amount,balance_after,category,created_at)
                    VALUES (?,?,?,?,?,'EXCHANGE_SWAP',?),(?,?,?,?,?,'EXCHANGE_SWAP',?)
                    """, no + "-OUT", user, swap.fromAsset(), swap.fromAmount().negate(), after.amount(swap.fromAsset()), at,
                    no + "-IN", user, swap.toAsset(), quote.toAmount(), after.amount(swap.toAsset()), at);
        }
        db.update("""
                INSERT INTO nx_robot_exchange_order(user_id,exchange_no,execution_key,from_asset,to_asset,
                    from_amount,to_amount,rate,gross_usdt,fee_usdt,status,created_at,completed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, user, no, key, swap.fromAsset(), swap.toAsset(), swap.fromAmount(), quote.toAmount(),
                quote.price(), quote.gross(), quote.fee(), status, at, quote.blocked() ? null : at);
        var response = state(user, after, caps, 1, 50, null);
        response.put("order", new ExchangeRow(no, swap.fromAsset(), swap.toAsset(), swap.fromAmount(),
                quote.toAmount(), quote.price(), status, at));
        response.put("receiptId", no);
        if (quote.blocked()) response.put("gate", status);
        else {
            response.put("feeUsdt", quote.fee());
            response.put("feeAllocation", Map.of("burnPoolUsdt", BigDecimal.ZERO, "feeBufferUsdt", BigDecimal.ZERO));
        }
        var result = ApiResult.ok(response);
        // Store the response as text inside the receipt so MySQL JSON numbers cannot round wallet decimals.
        try {
            commands.record(user, SCOPE, key, swap.retainedFingerprint(), ApiResult.ok(json.writeValueAsString(response)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to serialize robot exchange receipt", ex);
        }
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResult<Map<String, Object>> recovery(long user, String rawKey, SwapRequest request) {
        var swap = AppExchangeService.normalize(request);
        if (!StringUtils.hasText(rawKey)) throw new BizException(422, "IDEMPOTENCY_KEY_REQUIRED");
        String key = rawKey.trim();
        if (key.length() > 128) throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        // Read behind any swap already holding the account lock before resolving its outcome.
        accounts.lockActiveAccount(user);
        ApiResult<Map<String, Object>> retained;
        try {
            retained = replay(user, key, swap);
        } catch (BizException rejection) {
            return switch (rejection.getMessage()) {
                case "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH" -> recovery("MISMATCH", null);
                case "IDEMPOTENCY_RESULT_UNKNOWN" -> recovery("UNKNOWN", null);
                default -> throw rejection;
            };
        }
        if (retained == null) return recovery("NOT_FOUND", null);
        if (retained.getCode() != 0) return recovery("FAILED", null);
        var order = db.query("""
                SELECT exchange_no,from_asset,to_asset,from_amount,to_amount,rate,status,created_at
                FROM nx_robot_exchange_order WHERE user_id=? AND execution_key=?
                """, this::row, user, key).stream().findFirst().orElse(null);
        return order == null ? recovery("UNKNOWN", null) : recovery("SUCCEEDED", order);
    }

    private ApiResult<Map<String, Object>> replay(long user, String key, NormalizedSwap swap) {
        var receipt = commands.replay(user, SCOPE, key, swap.retainedFingerprint(), String.class);
        if (receipt == null) return null;
        if (receipt.getCode() != 0) return ApiResult.fail(receipt.getCode(), receipt.getMessage());
        try {
            Map<String, Object> response = json.readerFor(new TypeReference<Map<String, Object>>() {})
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(receipt.getData());
            return ApiResult.ok(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to read robot exchange receipt", ex);
        }
    }

    private ApiResult<Map<String, Object>> recovery(String status, ExchangeRow order) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("sourceEnvironment", "PRODUCTION");
        response.put("runId", "");
        if (order != null) response.put("order", order);
        return ApiResult.ok(response);
    }

    private Map<String, Object> state(long user, Wallet wallet, Map<String, Object> caps, int requestedPage,
            int requestedSize, String snapshot) {
        int page = Math.max(1, requestedPage);
        int size = Math.max(1, Math.min(100, requestedSize));
        long boundary = HistorySnapshotId.resolve(snapshot, () -> db.queryForObject("""
                SELECT COALESCE(MAX(id),0) FROM nx_robot_exchange_order WHERE user_id=?
                """, Long.class, user));
        var rows = db.query("""
                SELECT exchange_no,from_asset,to_asset,from_amount,to_amount,rate,status,created_at
                FROM nx_robot_exchange_order WHERE user_id=? AND id<=? ORDER BY id DESC LIMIT ? OFFSET ?
                """, this::row, user, boundary, size, (long) (page - 1) * size);
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_exchange_order WHERE user_id=? AND id<=?",
                Long.class, user, boundary);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("caps", caps);
        response.put("wallet", Map.of("usdtAvailable", market.usdtBalance(wallet.usdt()), "nexAvailable", market.money(wallet.uvt())));
        response.put("todayUserUsedUsdt", market.money(db.queryForObject(VOLUME + " AND completed_at>="
                + BusinessPeriodSql.Legacy.DAY_START, BigDecimal.class, user)));
        response.put("todayPlatformUsedUsdt", market.money(publicFacts.platformTodayUsdt()));
        response.put("lifetimeExchangedUsdt", market.money(db.queryForObject(VOLUME, BigDecimal.class, user)));
        response.put("orders", rows);
        response.put("ordersPage", Map.of("total", total, "pageNum", page, "pageSize", size, "snapshotId", Long.toString(boundary)));
        response.put("serverCanonical", true);
        response.put("sourceEnvironment", "PRODUCTION");
        response.put("runId", "");
        return response;
    }

    private Wallet wallet(long user, boolean lock) {
        return db.query("SELECT usdt,uvt FROM nx_robot_wallet WHERE user_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> new Wallet(rs.getBigDecimal(1), rs.getBigDecimal(2)), user).stream().findFirst()
                .orElseThrow(() -> new BizException(409, "EXCHANGE_WALLET_NOT_FOUND"));
    }

    private ExchangeRow row(ResultSet rs, int index) throws SQLException {
        return new ExchangeRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
                rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getString(7), rs.getObject(8, LocalDateTime.class));
    }

    private record Wallet(BigDecimal usdt, BigDecimal uvt) {
        BigDecimal amount(String asset) { return "USDT".equals(asset) ? usdt : uvt; }
    }
    private record Quote(BigDecimal price, BigDecimal gross, BigDecimal fee, BigDecimal toAmount, boolean blocked) {}
}
