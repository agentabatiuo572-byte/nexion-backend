package ffdd.opsconsole.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.AutomapConstructor;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AppWalletBillsMapper extends BaseMapper<Object> {
    String BILL_COLUMNS = """
            SELECT l.id,l.biz_no bizNo,l.biz_type bizType,UPPER(l.asset) asset,UPPER(l.direction) direction,
                   l.amount,l.balance_after balanceAfter,UPPER(l.status) status,l.remark,l.created_at createdAt,
                   CASE WHEN h.state='FROZEN' THEN 'FROZEN' END holdState
            """;

    String VISIBLE_BILLS = """
              FROM nx_visible_wallet_ledger l
              LEFT JOIN nx_registration_gift_hold h
                ON BINARY l.biz_type=BINARY 'REGISTRATION_GIFT_HOLD'
               AND l.status='PENDING' AND l.direction='IN' AND l.asset IN ('USDT','UVT')
               AND BINARY RIGHT(l.biz_no,5)=BINARY ':HOLD'
               AND h.settlement_no=LEFT(l.biz_no,CHAR_LENGTH(l.biz_no)-5)
               AND BINARY h.settlement_no=BINARY LEFT(l.biz_no,CHAR_LENGTH(l.biz_no)-5)
               AND h.user_id=l.user_id AND h.sandbox=0 AND COALESCE(h.run_id,'')=''
             WHERE l.user_id=#{userId} AND l.is_deleted=0
               AND (h.state IS NULL OR h.state!='RELEASED')
            """;

    @Select("SELECT sandbox,UTC_TIMESTAMP(6) snapshotAt FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 LIMIT 1")
    UserScope userScope(@Param("userId") Long userId);

    @Select("""
            <script>
            SELECT ledger_id ledgerId,chain_id chainId,txid,gross_amount grossAmount,fee_amount feeAmount,net_amount netAmount
              FROM nx_cregis_deposit_event
             WHERE user_id=#{userId} AND chain_id IN ('2510','60') AND ledger_id IN
             <foreach collection="ledgerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<DepositDetail> depositDetails(@Param("userId") long userId, @Param("ledgerIds") List<Long> ledgerIds);

    record DepositDetail(long ledgerId, String chainId, String txid, BigDecimal grossAmount,
                         BigDecimal feeAmount, BigDecimal netAmount) { }

    @Select("""
            <script>
            SELECT i.intent_no intentNo, o.order_no orderNo
              FROM nx_purchase_payment_intent i
              JOIN nx_order o ON o.order_no=JSON_UNQUOTE(JSON_EXTRACT(i.payload_json,'$.orderNo'))
                 AND o.user_id=i.user_id AND o.is_deleted=0
             WHERE i.user_id=#{userId} AND i.kind='ORDER_PAY' AND i.bank_provider='ALLPAY'
               AND i.status='REFUNDED' AND JSON_UNQUOTE(JSON_EXTRACT(i.refund_receipt_json,'$.method'))='WALLET'
               AND i.intent_no IN
             <foreach collection="intentNos" item="no" open="(" separator="," close=")">#{no}</foreach>
            </script>
            """)
    List<PurchaseRefundOrder> purchaseRefundOrders(@Param("userId") long userId, @Param("intentNos") List<String> intentNos);

    record PurchaseRefundOrder(String intentNo, String orderNo) { }

    /** Match manual refunds and ambiguous legacy keys against the same rounds as payout refund history. */
    @Select(AppWithdrawalMapper.WITHDRAWAL_REFUND_ORDER_KEYS + AppWithdrawalMapper.WITHDRAWAL_REFUND_ROUND_ROWS
            + AppWithdrawalMapper.WITHDRAWAL_REFUND_LEDGER_KEYS + """
            , wallet_keys AS (
                SELECT w.user_id,w.payout_attempt_no,k.biz_type,k.direction,k.asset,k.suffix,
                       CASE k.biz_type
                           WHEN 'WITHDRAW_REFUND' THEN w.review_usdt_key
                           WHEN 'WITHDRAW_FEE_OFFSET_REFUND' THEN w.review_uvt_key
                           ELSE CONCAT(w.round_key,k.suffix) END AS biz_no,
                       CASE k.biz_type
                           WHEN 'WITHDRAW_REFUND' THEN w.amount
                           WHEN 'WITHDRAW_FEE_OFFSET_REFUND' THEN w.d2_nex_burned END AS manual_amount
                  FROM refund_orders w
                 CROSS JOIN (
                     SELECT 'WITHDRAW_NET_PRINCIPAL' biz_type,'OUT' direction,'USDT' asset,':USDT:PRINCIPAL' suffix
                     UNION ALL SELECT 'WITHDRAW_NETWORK_FEE','OUT','USDT',':USDT:NETWORK_FEE'
                     UNION ALL SELECT 'WITHDRAW_PENALTY_FEE','OUT','USDT',':USDT:PENALTY_FEE'
                     UNION ALL SELECT 'WITHDRAW_BANK_FEE','OUT','USDT',':USDT:BANK_FEE'
                     UNION ALL SELECT 'WITHDRAW_FEE_OFFSET','OUT','UVT',':NEX:OFFSET'
                     UNION ALL SELECT 'WITHDRAW_PAYOUT_REFUND','IN','USDT',':PAYOUT:USDT:REFUND'
                     UNION ALL SELECT 'WITHDRAW_PAYOUT_NEX_REFUND','IN','UVT',':PAYOUT:NEX:REFUND'
                     UNION ALL SELECT 'WITHDRAW_REFUND','IN','USDT',NULL
                     UNION ALL SELECT 'WITHDRAW_FEE_OFFSET_REFUND','IN','UVT',NULL
                 ) k
            )
            SELECT l.id ledgerId, MAX(w.payout_attempt_no) payoutAttemptNo
              FROM nx_wallet_ledger l
              JOIN wallet_keys w ON w.user_id=l.user_id
               AND w.biz_no=l.biz_no AND CAST(w.biz_no AS BINARY)=CAST(l.biz_no AS BINARY)
               AND w.biz_type=l.biz_type AND w.direction=l.direction AND w.asset=l.asset
               AND (w.suffix IS NOT NULL OR (l.status='SUCCESS' AND l.amount=w.manual_amount))
             WHERE l.user_id=#{userId} AND l.is_deleted=0 AND l.amount&gt;0
               AND l.id IN
             <foreach collection="ledgerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
             GROUP BY l.id
            HAVING COUNT(*)=1
            </script>
            """)
    List<WithdrawalBillAttempt> withdrawalBillAttempts(@Param("userId") long userId,
                                                         @Param("ledgerIds") List<Long> ledgerIds);

    record WithdrawalBillAttempt(long ledgerId, int payoutAttemptNo) { }

    // D4 embeds the commission event ID in its release and reversal business numbers.
    @Select("""
            <script>
            SELECT l.id
              FROM nx_visible_wallet_ledger l
              JOIN nx_commission_event e ON e.id = CASE
                   WHEN REGEXP_LIKE(l.biz_no, '^F5-COMMISSION-[1-9][0-9]{0,18}-', 'c')
                   THEN CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(l.biz_no, '-', 3), '-', -1) AS UNSIGNED)
                   END
               AND e.user_id=l.user_id AND e.currency='USDT' AND e.is_deleted=0
               AND e.commission_type='vrank_salary'
             WHERE l.user_id=#{userId} AND l.is_deleted=0 AND l.asset='USDT' AND l.biz_type='TEAM_COMMISSION'
               AND l.biz_no=CONCAT('F5-COMMISSION-', e.id,
                   CASE l.direction WHEN 'IN' THEN '-RELEASE' WHEN 'OUT' THEN '-REVERSE' END)
               AND l.id IN
             <foreach collection="ledgerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Long> salaryLedgerIds(@Param("userId") long userId, @Param("ledgerIds") List<Long> ledgerIds);

    /** Compatibility overload; the mapped statement remains the 3-argument paged query. */
    default List<LedgerRow> rows(Long userId, int limit) {
        return rows(userId, limit, 0);
    }

    @Select(BILL_COLUMNS + VISIBLE_BILLS + """
             ORDER BY l.created_at DESC,l.id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    List<LedgerRow> rows(@Param("userId") Long userId, @Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(1) " + VISIBLE_BILLS)
    long count(@Param("userId") Long userId);

    @Select("""
            <script>
            """ + BILL_COLUMNS + VISIBLE_BILLS + """
             <if test="asset != null">AND UPPER(asset)=#{asset}</if>
             <if test="direction != null">AND UPPER(direction)=#{direction} AND COALESCE(amount,0)&gt;0</if>
             <if test="category != null">
               AND UPPER(direction)='IN' AND COALESCE(amount,0)&gt;0
                AND CASE
                  WHEN UPPER(COALESCE(biz_type,''))='TRIAL_CHARGE' THEN 'purchase'
                  WHEN UPPER(COALESCE(biz_type,'')) IN ('TRIAL_BONUS','DAILY_CHECK_IN') THEN 'reward'
                  WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'DEPOSIT|TOPUP|RECHARGE' THEN 'topup'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'WITHDRAW|PAYOUT' THEN 'withdraw'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REFERRAL|COMMISSION|UNILEVEL|BINARY|LEADERSHIP' THEN 'refer'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'STAKE|STAKING' THEN IF(UPPER(direction)='IN','unstake','stake')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EXCHANGE|SWAP' THEN 'swap'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'ACHIEVEMENT|MILESTONE|QUEST' THEN 'achievement'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REWARD|BONUS' THEN 'reward'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'PURCHASE|ORDER|REPURCHASE|GENESIS|TRADE_IN' THEN IF(UPPER(direction)='IN','earn','purchase')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EARN|RELEASE|TASK|TRIAL' THEN 'earn'
                 ELSE 'other' END IN ('refer','achievement','reward')
             </if>
             ORDER BY l.created_at DESC,l.id DESC LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<LedgerRow> rowsFiltered(@Param("userId") Long userId, @Param("limit") int limit,
                                 @Param("offset") int offset, @Param("asset") String asset,
                                 @Param("direction") String direction, @Param("category") String category);

    @Select("""
            <script>
            SELECT COUNT(1)
            """ + VISIBLE_BILLS + """
             <if test="asset != null">AND UPPER(asset)=#{asset}</if>
             <if test="direction != null">AND UPPER(direction)=#{direction} AND COALESCE(amount,0)&gt;0</if>
             <if test="category != null">
               AND UPPER(direction)='IN' AND COALESCE(amount,0)&gt;0
                AND CASE
                  WHEN UPPER(COALESCE(biz_type,''))='TRIAL_CHARGE' THEN 'purchase'
                  WHEN UPPER(COALESCE(biz_type,'')) IN ('TRIAL_BONUS','DAILY_CHECK_IN') THEN 'reward'
                  WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'DEPOSIT|TOPUP|RECHARGE' THEN 'topup'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'WITHDRAW|PAYOUT' THEN 'withdraw'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REFERRAL|COMMISSION|UNILEVEL|BINARY|LEADERSHIP' THEN 'refer'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'STAKE|STAKING' THEN IF(UPPER(direction)='IN','unstake','stake')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EXCHANGE|SWAP' THEN 'swap'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'ACHIEVEMENT|MILESTONE|QUEST' THEN 'achievement'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REWARD|BONUS' THEN 'reward'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'PURCHASE|ORDER|REPURCHASE|GENESIS|TRADE_IN' THEN IF(UPPER(direction)='IN','earn','purchase')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EARN|RELEASE|TASK|TRIAL' THEN 'earn'
                 ELSE 'other' END IN ('refer','achievement','reward')
             </if>
            </script>
            """)
    long countFiltered(@Param("userId") Long userId, @Param("asset") String asset,
                       @Param("direction") String direction, @Param("category") String category);

    @Select("""
            <script>
            """ + BILL_COLUMNS + VISIBLE_BILLS + """
             <if test="asset != null">AND UPPER(asset)=#{asset}</if>
             <if test="direction != null">AND UPPER(direction)=#{direction} AND COALESCE(amount,0)&gt;0</if>
             <if test="category != null">
               AND UPPER(direction)='IN' AND COALESCE(amount,0)&gt;0
                AND CASE
                  WHEN UPPER(COALESCE(biz_type,''))='TRIAL_CHARGE' THEN 'purchase'
                  WHEN UPPER(COALESCE(biz_type,'')) IN ('TRIAL_BONUS','DAILY_CHECK_IN') THEN 'reward'
                  WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'DEPOSIT|TOPUP|RECHARGE' THEN 'topup'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'WITHDRAW|PAYOUT' THEN 'withdraw'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REFERRAL|COMMISSION|UNILEVEL|BINARY|LEADERSHIP' THEN 'refer'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'STAKE|STAKING' THEN IF(UPPER(direction)='IN','unstake','stake')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EXCHANGE|SWAP' THEN 'swap'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'ACHIEVEMENT|MILESTONE|QUEST' THEN 'achievement'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REWARD|BONUS' THEN 'reward'
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'PURCHASE|ORDER|REPURCHASE|GENESIS|TRADE_IN' THEN IF(UPPER(direction)='IN','earn','purchase')
                 WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EARN|RELEASE|TASK|TRIAL' THEN 'earn'
                 ELSE 'other' END IN ('refer','achievement','reward')
             </if>
             <if test="cursorCreatedAt != null">
               AND (l.created_at &lt; #{cursorCreatedAt} OR (l.created_at = #{cursorCreatedAt} AND l.id &lt; #{cursorId}))
             </if>
             ORDER BY l.created_at DESC,l.id DESC LIMIT #{limit}
            </script>
            """)
    List<LedgerRow> rowsAfter(@Param("userId") Long userId, @Param("limit") int limit,
                              @Param("asset") String asset, @Param("direction") String direction,
                              @Param("category") String category, @Param("cursorCreatedAt") LocalDateTime cursorCreatedAt,
                              @Param("cursorId") Long cursorId);

    @Select("""
            SELECT /*+ NO_MERGE(scoped) */
              COALESCE(SUM(CASE WHEN bill_category IN ('refer','achievement','reward') AND UPPER(direction)='IN'
                AND NOT (UPPER(biz_type)='TEAM_COMMISSION' AND UPPER(status)='CANCELLED')
                AND COALESCE(amount,0)>0 AND UPPER(asset)='USDT' THEN GREATEST(COALESCE(amount,0),0) ELSE 0 END),0) rewardsUsdt,
              COALESCE(SUM(CASE WHEN bill_category IN ('refer','achievement','reward') AND UPPER(direction)='IN'
                AND NOT (UPPER(biz_type)='TEAM_COMMISSION' AND UPPER(status)='CANCELLED')
                AND COALESCE(amount,0)>0 AND UPPER(asset)='UVT' THEN GREATEST(COALESCE(amount,0),0) ELSE 0 END),0) rewardsNex,
              MAX(CASE WHEN bill_category IN ('refer','achievement','reward') AND UPPER(direction)='IN'
                AND NOT (UPPER(biz_type)='TEAM_COMMISSION' AND UPPER(status)='CANCELLED')
                AND COALESCE(amount,0)>0 THEN created_at END) latestRewardAt,
              COALESCE(SUM(CASE WHEN created_at >= #{dayStart} AND created_at < #{nextDay}
                AND UPPER(asset)='UVT' AND UPPER(status) IN ('SUCCESS','POSTED','COMPLETED','CONFIRMED','PENDING')
                THEN CASE WHEN UPPER(direction)='IN' THEN GREATEST(COALESCE(amount,0),0)
                          ELSE -GREATEST(COALESCE(amount,0),0) END ELSE 0 END),0) todayNexEarn,
              COALESCE(SUM(CASE WHEN UPPER(asset)='UVT' AND UPPER(status)='PENDING'
                THEN GREATEST(COALESCE(amount,0),0) ELSE 0 END),0) pendingNex,
              COALESCE(SUM(CASE WHEN created_at >= #{monthStart} AND created_at < #{nextMonth} THEN 1 ELSE 0 END),0) monthBillCount,
              COALESCE(SUM(CASE WHEN bill_category IN ('refer','achievement','reward') AND UPPER(direction)='IN'
                AND UPPER(asset)='UVT' AND UPPER(status) IN ('SUCCESS','POSTED','COMPLETED','CONFIRMED')
                THEN GREATEST(COALESCE(amount,0),0) ELSE 0 END),0) settledRewardsNex,
              GREATEST(COALESCE(SUM(CASE WHEN UPPER(asset)='UVT'
                AND UPPER(status) IN ('SUCCESS','POSTED','COMPLETED','CONFIRMED') THEN CASE
                  WHEN UPPER(biz_type)='WITHDRAW_FEE_OFFSET' AND UPPER(direction)='OUT'
                    THEN GREATEST(COALESCE(amount,0),0)
                  WHEN UPPER(biz_type) IN ('WITHDRAW_FEE_OFFSET_REFUND','WITHDRAW_PAYOUT_NEX_REFUND')
                    AND UPPER(direction)='IN' THEN -GREATEST(COALESCE(amount,0),0)
                  ELSE 0 END ELSE 0 END),0),0) withdrawalOffsetNexSpent
              FROM (
                SELECT asset,direction,amount,status,created_at,biz_type,
                  CASE
                    WHEN UPPER(COALESCE(biz_type,''))='TRIAL_CHARGE' THEN 'purchase'
                    WHEN UPPER(COALESCE(biz_type,'')) IN ('TRIAL_BONUS','DAILY_CHECK_IN') THEN 'reward'
                    WHEN CAST(UPPER(COALESCE(biz_type,'')) AS BINARY)=CAST('COMPUTE_TASK_REWARD' AS BINARY) THEN 'reward'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'DEPOSIT|TOPUP|RECHARGE' THEN 'topup'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'WITHDRAW|PAYOUT' THEN 'withdraw'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REFERRAL|COMMISSION|UNILEVEL|BINARY|LEADERSHIP' THEN 'refer'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'STAKE|STAKING' THEN IF(UPPER(direction)='IN','unstake','stake')
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EXCHANGE|SWAP' THEN 'swap'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'ACHIEVEMENT|MILESTONE|QUEST' THEN 'achievement'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'REWARD|BONUS' THEN 'reward'
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'PURCHASE|ORDER|REPURCHASE|GENESIS|TRADE_IN' THEN IF(UPPER(direction)='IN','earn','purchase')
                    WHEN UPPER(COALESCE(biz_type,'')) REGEXP 'EARN|RELEASE|TASK|TRIAL' THEN 'earn'
                    ELSE 'other' END bill_category
            """ + VISIBLE_BILLS + """
              ) scoped
            """)
    SummaryRow summary(@Param("userId") Long userId, @Param("dayStart") LocalDateTime dayStart,
                       @Param("nextDay") LocalDateTime nextDay, @Param("monthStart") LocalDateTime monthStart,
                       @Param("nextMonth") LocalDateTime nextMonth);

    @Select(BILL_COLUMNS + VISIBLE_BILLS + """
               AND UPPER(l.asset)='UVT'
               AND UPPER(status) NOT IN ('FAILED','REJECTED','CANCELLED')
             ORDER BY l.created_at DESC,l.id DESC LIMIT #{limit}
            """)
    List<LedgerRow> recentNexRows(@Param("userId") Long userId, @Param("limit") int limit);

    record UserScope(Integer sandbox, LocalDateTime snapshotAt) {
        public UserScope(Integer sandbox) {
            this(sandbox, null);
        }
    }
    record LedgerRow(Long id, String bizNo, String bizType, String asset, String direction,
                     BigDecimal amount, BigDecimal balanceAfter, String status, String remark,
                     LocalDateTime createdAt, String holdState) {
        @AutomapConstructor
        public LedgerRow { }

        public LedgerRow(Long id, String bizNo, String bizType, String asset, String direction,
                         BigDecimal amount, BigDecimal balanceAfter, String status, String remark,
                         LocalDateTime createdAt) {
            this(id, bizNo, bizType, asset, direction, amount, balanceAfter, status, remark, createdAt, null);
        }
    }
    record SummaryRow(BigDecimal rewardsUsdt, BigDecimal rewardsNex, LocalDateTime latestRewardAt,
                      BigDecimal todayNexEarn, BigDecimal pendingNex, Long monthBillCount,
                      BigDecimal settledRewardsNex, BigDecimal withdrawalOffsetNexSpent) {
        public SummaryRow(BigDecimal rewardsUsdt, BigDecimal rewardsNex, LocalDateTime latestRewardAt,
                          BigDecimal todayNexEarn, BigDecimal pendingNex, Long monthBillCount) {
            this(rewardsUsdt, rewardsNex, latestRewardAt, todayNexEarn, pendingNex, monthBillCount, null, null);
        }
    }
}
