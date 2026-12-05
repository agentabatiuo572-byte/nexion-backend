package ffdd.opsconsole.finance.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import ffdd.opsconsole.finance.mapper.DepositOrderMapper;
import ffdd.opsconsole.finance.mapper.SupportListFundsMapper;
import ffdd.opsconsole.user.domain.UserLatestFundActivityView;
import ffdd.opsconsole.user.mapper.UserLatestFundActivityMapper;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class SupportListFundsDirectPurchaseTest {

    @Test
    @SuppressWarnings("unchecked")
    void summaryAndListFundsIncludeDirectPurchaseBreakdownWithoutAddingStatusKeys() {
        var mapper = mock(SupportListFundsMapper.class);
        when(mapper.accounts(anyList(), anyInt())).thenReturn(List.of(
                row("customerId", 7L, "historyStart", LocalDateTime.of(2026, 11, 1, 0, 0),
                        "usdtAvailable", new BigDecimal("0.196747"), "uvtAvailable", BigDecimal.ZERO)));
        when(mapper.credits(anyList(), anyInt())).thenReturn(List.of(
                row("customerId", 7L, "asset", "USDT",
                        "total", new BigDecimal("579.120000"), "creditCount", 1L,
                        "walletTotal", BigDecimal.ZERO, "walletCount", 0L,
                        "directPurchaseTotal", new BigDecimal("579.120000"), "directPurchaseCount", 1L,
                        "anomaly", 0)));
        when(mapper.withdrawals(anyList(), anyInt())).thenReturn(List.of());

        var service = new SupportListFundsReadService(mapper);
        var summary = service.summary(7L);
        var currencies = (List<Map<String, Object>>) summary.get("currencies");
        var usdt = currencies.stream().filter(c -> "USDT".equals(c.get("currency"))).findFirst().orElseThrow();
        var deposit = (Map<String, Object>) usdt.get("deposit");
        var statuses = (Map<String, String>) usdt.get("fieldStatuses");

        assertThat(deposit)
                .containsEntry("total", "579.12")
                .containsEntry("count", 1L)
                .containsEntry("walletTotal", "0")
                .containsEntry("walletCount", 0L)
                .containsEntry("directPurchaseTotal", "579.12")
                .containsEntry("directPurchaseCount", 1L);
        assertThat(statuses).containsEntry("deposit.total", "READY").containsEntry("deposit.count", "READY")
                .doesNotContainKeys("deposit.walletTotal", "deposit.directPurchaseTotal");

        var listRow = service.listFunds(List.of(7L)).get(7L);
        var listDeposit = (Map<String, Object>) listRow.get("deposit");
        assertThat(listDeposit)
                .containsEntry("totalUsdt", "579.12")
                .containsEntry("count", 1L)
                .containsEntry("walletTotalUsdt", "0")
                .containsEntry("walletCount", 0L)
                .containsEntry("directPurchaseTotalUsdt", "579.12")
                .containsEntry("directPurchaseCount", 1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anomalyNullsAllDepositBreakdownFields() {
        var mapper = mock(SupportListFundsMapper.class);
        when(mapper.accounts(anyList(), anyInt())).thenReturn(List.of(
                row("customerId", 9L, "historyStart", LocalDateTime.of(2026, 11, 1, 0, 0),
                        "usdtAvailable", BigDecimal.ZERO, "uvtAvailable", BigDecimal.ZERO)));
        when(mapper.credits(anyList(), anyInt())).thenReturn(List.of(
                row("customerId", 9L, "asset", "USDT",
                        "total", new BigDecimal("100"), "creditCount", 1L,
                        "walletTotal", BigDecimal.ZERO, "walletCount", 0L,
                        "directPurchaseTotal", new BigDecimal("100"), "directPurchaseCount", 1L,
                        "anomaly", 1)));
        when(mapper.withdrawals(anyList(), anyInt())).thenReturn(List.of());

        var service = new SupportListFundsReadService(mapper);
        var currencies = (List<Map<String, Object>>) service.summary(9L).get("currencies");
        var usdt = currencies.stream().filter(c -> "USDT".equals(c.get("currency"))).findFirst().orElseThrow();
        var deposit = (Map<String, Object>) usdt.get("deposit");
        var statuses = (Map<String, String>) usdt.get("fieldStatuses");
        var reasons = (Map<String, String>) usdt.get("reasons");

        assertThat(deposit)
                .containsEntry("total", null)
                .containsEntry("count", null)
                .containsEntry("walletTotal", null)
                .containsEntry("walletCount", null)
                .containsEntry("directPurchaseTotal", null)
                .containsEntry("directPurchaseCount", null);
        assertThat(statuses).containsEntry("deposit.total", "UNKNOWN").containsEntry("deposit.count", "UNKNOWN");
        assertThat(reasons).containsEntry("deposit.total", "DEPOSIT_CREDIT_ANOMALY");
    }

    @Test
    @SuppressWarnings("unchecked")
    @EnabledIfEnvironmentVariable(named = "NEXION_DIRECT_INFLOW_MYSQL_IT", matches = "true")
    void realMySqlMappersCountDirectPurchasePaidPrincipalExcludeDiscountsAndUnpaidAndFlagReorg() throws Exception {
        String host = System.getenv().getOrDefault("NEXION_TEST_MYSQL_HOST", "127.0.0.1:3306");
        String user = System.getenv().getOrDefault("NEXION_TEST_MYSQL_USER", "root");
        String password = System.getenv("NEXION_TEST_MYSQL_PASSWORD");
        String schema = "nexion_dp_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String adminUrl = "jdbc:mysql://" + host + "/?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";
        String schemaUrl = "jdbc:mysql://" + host + "/" + schema + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";

        try (Connection admin = DriverManager.getConnection(adminUrl, user, password);
             Statement stmt = admin.createStatement()) {
            stmt.execute("CREATE DATABASE `" + schema + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try (Connection conn = DriverManager.getConnection(schemaUrl, user, password)) {
            createMinimalSchema(conn);
            insertFixtures(conn);

            Configuration config = new Configuration(new Environment("direct-purchase-it",
                    new JdbcTransactionFactory(), new DriverManagerDataSource(schemaUrl, user, password)));
            config.addMapper(SupportListFundsMapper.class);
            config.addMapper(DepositOrderMapper.class);
            config.addMapper(UserLatestFundActivityMapper.class);

            try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession()) {
                var listMapper = session.getMapper(SupportListFundsMapper.class);
                var depositMapper = session.getMapper(DepositOrderMapper.class);
                var latestMapper = session.getMapper(UserLatestFundActivityMapper.class);

                // User 101: 0 wallet deposits, 1 delivered TRIAL_CONVERT direct purchase (catalog 649, discount 70, subtotalUsdt 579.00, totalUsdt 589.00)
                // plus 1 EXPIRED direct purchase (must NOT be counted in totals).
                var credits101 = listMapper.credits(List.of(101L), 28800);
                assertThat(credits101).hasSize(1);
                var row101 = credits101.get(0);
                assertThat(new BigDecimal(row101.get("total").toString())).isEqualByComparingTo("579.00");
                assertThat(((Number) row101.get("creditCount")).longValue()).isEqualTo(1L);
                assertThat(new BigDecimal(row101.get("walletTotal").toString())).isEqualByComparingTo("0");
                assertThat(((Number) row101.get("walletCount")).longValue()).isEqualTo(0L);
                assertThat(new BigDecimal(row101.get("directPurchaseTotal").toString())).isEqualByComparingTo("579.00");
                assertThat(((Number) row101.get("directPurchaseCount")).longValue()).isEqualTo(1L);
                assertThat(((Number) row101.get("anomaly")).longValue()).isEqualTo(0L);

                var flows101 = listMapper.creditedFlows(new LinkedHashMap<>(Map.of(
                        "ids", List.of(101L), "storageOffsetSeconds", 28800,
                        "currency", "USDT", "kind", "DEPOSIT", "group", "CREDITED", "limit", 10, "offset", 0)));
                assertThat(flows101).hasSize(1);
                assertThat(flows101.get(0)).containsEntry("bizNo", "PPI-TRIAL-101")
                        .containsEntry("status", "DELIVERED")
                        .containsEntry("paymentCurrency", "VND");
                assertThat(new BigDecimal(flows101.get(0).get("principal").toString())).isEqualByComparingTo("579.00");

                var legacy101 = depositMapper.supportCredits(101L);
                assertThat(legacy101).hasSize(1);
                assertThat(new BigDecimal(legacy101.get(0).get("creditedDepositTotal").toString())).isEqualByComparingTo("579.00");
                assertThat(depositMapper.supportCreditAnomalies(101L)).isEmpty();

                UserLatestFundActivityView latest101 = latestMapper.latestDeposit(101L, LocalDateTime.of(2026, 12, 5, 12, 0));
                assertThat(latest101).isNotNull();
                assertThat(latest101.sourceType()).isEqualTo("DIRECT_PURCHASE");
                assertThat(latest101.sourceId()).isPositive();
                assertThat(latest101.bizNo()).isEqualTo("PPI-TRIAL-101");
                assertThat(latest101.amount()).isEqualByComparingTo("579.00");
                assertThat(latest101.status()).isEqualTo("DELIVERED");
                assertThat(latest101.paymentCurrency()).isEqualTo("VND");
                assertThat(latest101.paymentAmount()).isEqualByComparingTo("14950000");

                // User 102: 100 wallet deposit + 250.50 direct purchase = 350.50 total
                var credits102 = listMapper.credits(List.of(102L), 28800);
                assertThat(credits102).hasSize(1);
                var row102 = credits102.get(0);
                assertThat(new BigDecimal(row102.get("total").toString())).isEqualByComparingTo("350.50");
                assertThat(((Number) row102.get("creditCount")).longValue()).isEqualTo(2L);
                assertThat(new BigDecimal(row102.get("walletTotal").toString())).isEqualByComparingTo("100.00");
                assertThat(((Number) row102.get("walletCount")).longValue()).isEqualTo(1L);
                assertThat(new BigDecimal(row102.get("directPurchaseTotal").toString())).isEqualByComparingTo("250.50");
                assertThat(((Number) row102.get("directPurchaseCount")).longValue()).isEqualTo(1L);
                assertThat(((Number) row102.get("anomaly")).longValue()).isEqualTo(0L);

                // User 103: delivered direct purchase flagged with PAYMENT_REORG_REVIEW -> anomaly = 1
                var credits103 = listMapper.credits(List.of(103L), 28800);
                assertThat(credits103).hasSize(1);
                assertThat(((Number) credits103.get(0).get("anomaly")).longValue()).isEqualTo(1L);
                assertThat(depositMapper.supportCreditAnomalies(103L)).hasSize(1);
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(adminUrl, user, password);
                 Statement stmt = admin.createStatement()) {
                stmt.execute("DROP DATABASE IF EXISTS `" + schema + "`");
            }
        }
    }

    private static void createMinimalSchema(Connection conn) throws Exception {
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE nx_user (id BIGINT PRIMARY KEY, sandbox TINYINT NOT NULL DEFAULT 0, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_user_wallet (id BIGINT PRIMARY KEY AUTO_INCREMENT, user_id BIGINT NOT NULL, usdt_available DECIMAL(24,6) NOT NULL DEFAULT 0, nex_available DECIMAL(24,6) NOT NULL DEFAULT 0, sandbox TINYINT NOT NULL DEFAULT 0, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_config_item (id BIGINT PRIMARY KEY AUTO_INCREMENT, config_key VARCHAR(128) NOT NULL, config_value VARCHAR(255), status TINYINT NOT NULL DEFAULT 1, is_deleted TINYINT NOT NULL DEFAULT 0, created_at DATETIME NOT NULL)");
            s.execute("CREATE TABLE nx_support_payment_history_birth (id BIGINT PRIMARY KEY AUTO_INCREMENT, customer_id BIGINT NOT NULL, capture_protocol VARCHAR(64), birth_origin VARCHAR(64), sandbox_at_birth TINYINT, environment_status VARCHAR(32), birth_db_utc DATETIME(6))");
            s.execute("CREATE TABLE nx_wallet_ledger (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, biz_no VARCHAR(128) NOT NULL, biz_type VARCHAR(64) NOT NULL, asset VARCHAR(16) NOT NULL, amount DECIMAL(24,6) NOT NULL, direction VARCHAR(8) NOT NULL, status VARCHAR(32) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0, created_at DATETIME(6) NOT NULL)");
            s.execute("CREATE TABLE nx_deposit_order (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, deposit_no VARCHAR(128) NOT NULL, asset VARCHAR(16) NOT NULL, amount DECIMAL(24,6) NOT NULL, status VARCHAR(32) NOT NULL, ledger_id BIGINT NULL, created_at DATETIME(6) NOT NULL, confirmed_at DATETIME(6) NULL, credited_at DATETIME(6) NULL, updated_at DATETIME(6) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_cregis_deposit_event (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, status VARCHAR(32) NOT NULL, ledger_id BIGINT NULL, net_amount DECIMAL(24,6) NOT NULL, created_at DATETIME(6) NOT NULL, credited_at DATETIME(6) NULL)");
            s.execute("CREATE TABLE nx_payment_record (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, payment_no VARCHAR(128) NOT NULL, order_no VARCHAR(128) NOT NULL, provider VARCHAR(64) NOT NULL, currency VARCHAR(16) NOT NULL, amount_usdt DECIMAL(24,6) NOT NULL, payment_status VARCHAR(32) NOT NULL, wallet_ledger_id BIGINT NULL, created_at DATETIME(6) NOT NULL, paid_at DATETIME(6) NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_topup_card_admission (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, order_no VARCHAR(128) NOT NULL, decision VARCHAR(32) NOT NULL, amount_usdt DECIMAL(24,6) NOT NULL, settlement_event_id VARCHAR(64) NULL, failure_event_id VARCHAR(64) NULL, expires_at DATETIME(6) NOT NULL, created_at DATETIME(6) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_order (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, order_no VARCHAR(128) NOT NULL, payment_no VARCHAR(128) NULL)");
            s.execute("CREATE TABLE nx_vietqr_reconciliation (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, reconciliation_no VARCHAR(128) NOT NULL, intent_no VARCHAR(128) NULL, credited_usdt DECIMAL(24,6) NOT NULL, payable_vnd DECIMAL(24,0) NULL, received_vnd DECIMAL(24,0) NULL, status VARCHAR(32) NOT NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_vietqr_intent (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, intent_no VARCHAR(128) NOT NULL, payment_rail VARCHAR(32) NOT NULL, settlement_target_type VARCHAR(32) NOT NULL, requested_usdt DECIMAL(24,6) NOT NULL, credited_usdt DECIMAL(24,6) NULL, payable_vnd DECIMAL(24,0) NULL, received_vnd DECIMAL(24,0) NULL, status VARCHAR(32) NOT NULL, expires_at DATETIME(6) NULL, matched_at DATETIME(6) NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_hdpay_payin_order (id BIGINT PRIMARY KEY, merchant_order_id VARCHAR(128) NOT NULL, amount_vnd DECIMAL(24,0) NOT NULL, settled_usdt DECIMAL(24,6) NULL, wallet_ledger_biz_no VARCHAR(128) NULL, settlement_status VARCHAR(32) NULL, settled_at DATETIME(6) NULL, submission_status VARCHAR(32) NULL, last_error_code VARCHAR(64) NULL, provider_status INT NULL, provider_order_id VARCHAR(128) NULL, expires_at DATETIME(6) NULL)");
            s.execute("CREATE TABLE nx_audit_log (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, action VARCHAR(64) NOT NULL, resource_type VARCHAR(64) NOT NULL, resource_id VARCHAR(128) NOT NULL, result VARCHAR(32) NOT NULL, created_at DATETIME(6) NOT NULL, is_deleted TINYINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE nx_purchase_payment_intent (intent_no VARCHAR(48) PRIMARY KEY, quote_id VARCHAR(48) NOT NULL, user_id BIGINT NOT NULL, kind VARCHAR(24) NOT NULL, payment_method VARCHAR(24) NOT NULL, command_key VARCHAR(128) NOT NULL, payload_json JSON NOT NULL, quote_json JSON NOT NULL, pricing_hash CHAR(64) NOT NULL, status VARCHAR(24) NOT NULL, reason VARCHAR(128) NOT NULL DEFAULT '', receipt_json JSON NULL, refund_receipt_json JSON NULL, paid_at DATETIME(6) NULL, confirmed_at DATETIME(6) NULL, expires_at DATETIME(6) NOT NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL)");
        }
    }

    private static void insertFixtures(Connection conn) throws Exception {
        try (Statement s = conn.createStatement()) {
            s.execute("INSERT INTO nx_config_item (config_key, config_value, status, is_deleted, created_at) VALUES ('E.catalog.b140.numbered', 'true', 1, 0, '2026-10-01 00:00:00')");
            s.execute("INSERT INTO nx_user (id, sandbox, is_deleted) VALUES (101, 0, 0), (102, 0, 0), (103, 0, 0)");
            s.execute("INSERT INTO nx_user_wallet (user_id, usdt_available, nex_available) VALUES (101, 0.196747, 0), (102, 10, 0), (103, 0, 0)");

            // User 101: Delivered trial conversion direct purchase (subtotalUsdt=579.00, totalUsdt=589.00, amountVnd=14950000) + earlier expired attempt
            s.execute("""
                INSERT INTO nx_purchase_payment_intent
                (intent_no, quote_id, user_id, kind, payment_method, command_key, payload_json, quote_json, pricing_hash, status, reason, receipt_json, paid_at, confirmed_at, expires_at, created_at, updated_at)
                VALUES
                ('PPI-EXPIRED-101', 'Q-EXP-101', 101, 'TRIAL_CONVERT', 'HDPAY_BANK', 'cmd-exp', '{}',
                 '{"subtotalUsdt":"579.00","businessAmountUsdt":"579.00","totalUsdt":"589.00","amountVnd":"14950000"}',
                 REPEAT('a', 64), 'EXPIRED', 'PAYMENT_TIMEOUT', NULL, NULL, NULL, '2026-12-02 20:15:00', '2026-12-02 20:00:00', '2026-12-02 20:15:00'),
                ('PPI-TRIAL-101', 'Q-101', 101, 'TRIAL_CONVERT', 'HDPAY_BANK', 'cmd-101', '{}',
                 '{"subtotalUsdt":"579.00","businessAmountUsdt":"579.00","totalUsdt":"589.00","amountVnd":"14950000"}',
                 REPEAT('b', 64), 'DELIVERED', '', '{"orderNo":"TRC-101"}', '2026-12-02 20:30:00', '2026-12-02 20:31:00', '2026-12-02 20:45:00', '2026-12-02 20:25:00', '2026-12-02 20:31:00')
                """);

            // User 102: 100 USDT chain deposit + 250.50 USDT BSC direct purchase
            s.execute("INSERT INTO nx_wallet_ledger (id, user_id, biz_no, biz_type, asset, amount, direction, status, is_deleted, created_at) VALUES (501, 102, 'DEP-102', 'CHAIN_TOPUP', 'USDT', 100.000000, 'IN', 'SUCCESS', 0, '2026-12-02 18:00:00')");
            s.execute("INSERT INTO nx_deposit_order (id, user_id, deposit_no, asset, amount, status, ledger_id, created_at, confirmed_at, credited_at, updated_at, is_deleted) VALUES (601, 102, 'DEP-102', 'USDT', 100.000000, 'CREDITED', 501, '2026-12-02 17:55:00', '2026-12-02 17:59:00', '2026-12-02 18:00:00', '2026-12-02 18:00:00', 0)");
            s.execute("""
                INSERT INTO nx_purchase_payment_intent
                (intent_no, quote_id, user_id, kind, payment_method, command_key, payload_json, quote_json, pricing_hash, status, reason, receipt_json, paid_at, confirmed_at, expires_at, created_at, updated_at)
                VALUES
                ('PPI-BSC-102', 'Q-102', 102, 'ORDER_PAY', 'CREGIS_USDT_BSC', 'cmd-102', '{}',
                 '{"subtotalUsdt":"250.50","businessAmountUsdt":"250.50","totalUsdt":"253.00"}',
                 REPEAT('c', 64), 'DELIVERED', '', '{"orderNo":"ORD-102"}', '2026-12-03 10:00:00', '2026-12-03 10:01:00', '2026-12-03 10:15:00', '2026-12-03 09:55:00', '2026-12-03 10:01:00')
                """);

            // User 103: Reorg review direct purchase
            s.execute("""
                INSERT INTO nx_purchase_payment_intent
                (intent_no, quote_id, user_id, kind, payment_method, command_key, payload_json, quote_json, pricing_hash, status, reason, receipt_json, paid_at, confirmed_at, expires_at, created_at, updated_at)
                VALUES
                ('PPI-REORG-103', 'Q-103', 103, 'TRIAL_CONVERT', 'CREGIS_USDT_BSC', 'cmd-103', '{}',
                 '{"subtotalUsdt":"579.00","businessAmountUsdt":"579.00","totalUsdt":"581.00"}',
                 REPEAT('d', 64), 'MANUAL_REVIEW', 'PAYMENT_REORG_REVIEW', '{"orderNo":"TRC-103"}', '2026-12-03 11:00:00', '2026-12-03 11:01:00', '2026-12-03 11:15:00', '2026-12-03 10:55:00', '2026-12-03 11:05:00')
                """);
        }
    }

    private static Map<String, Object> row(Object... entries) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) map.put((String) entries[i], entries[i + 1]);
        return map;
    }
}
