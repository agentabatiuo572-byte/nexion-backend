package ffdd.opsconsole.growth.mapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Row-locking persistence boundary for the server-authoritative H2 lifecycle. */
@Mapper
// Statement-only trial lifecycle boundary spanning users, claims, wallets and devices.
@SuppressWarnings("MybatisPlusBaseMapper")
public interface AppTrialLifecycleMapper extends ffdd.opsconsole.shared.canonical.mapper.HardwareQuotaPurchaseMapper,
        ffdd.opsconsole.shared.canonical.mapper.StandardTrialSkuMapper {

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "AND COALESCE(sandbox,0)=0 FOR UPDATE")
    Long lockActiveUser(@Param("userId") Long userId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status IN ('ACTIVE','FROZEN') "
            + "AND is_deleted=0 AND COALESCE(sandbox,0)=0 FOR UPDATE")
    Long lockTrialExpiryUser(@Param("userId") Long userId);

    @Select("SELECT id FROM nx_user WHERE id=#{userId} AND status='ACTIVE' AND is_deleted=0 "
            + "AND COALESCE(sandbox,0)=0 LIMIT 1")
    Long activeUser(@Param("userId") Long userId);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM nx_audit_log
             WHERE resource_type='TRIAL_SESSION' AND resource_id IN (#{claimNo}, CONCAT('trial-', #{claimNo}))
               AND action='H2_TRIAL_SESSION_CANCELLED' AND actor_type='ADMIN'
               AND CAST(JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.userId')) AS UNSIGNED)=#{userId}
               AND JSON_UNQUOTE(JSON_EXTRACT(detail_json,'$.idempotencyKey')) COLLATE utf8mb4_0900_ai_ci=#{key}
               AND is_deleted=0)
              OR EXISTS(SELECT 1 FROM nx_audit_log_archive
               WHERE content_sha256 IS NOT NULL
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceType'))='TRIAL_SESSION'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.resourceId')) IN (#{claimNo}, CONCAT('trial-', #{claimNo}))
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.action'))='H2_TRIAL_SESSION_CANCELLED'
                 AND JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.actorType'))='ADMIN'
                 AND JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.userId'))=CAST(#{userId} AS CHAR)
                 AND JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(cold_payload,'$.detail')),'$.idempotencyKey'))
                   COLLATE utf8mb4_0900_ai_ci=#{key})
            """)
    boolean legacyOpsCancelled(@Param("userId") Long userId, @Param("claimNo") String claimNo, @Param("key") String key);

    @Select("""
            SELECT id FROM nx_user
             WHERE id=#{userId}
               AND REPLACE(TRIM(COALESCE(country_code,'')),'+','')=REPLACE(#{countryCode},'+','')
               AND phone=#{phone} AND sandbox=1 AND status='ACTIVE' AND is_deleted=0
             LIMIT 1 FOR UPDATE
            """)
    Long lockDevelopmentUser(@Param("userId") Long userId,
                             @Param("countryCode") String countryCode,
                             @Param("phone") String phone);

    @Select("""
            SELECT id FROM nx_user
             WHERE id=#{userId}
               AND REPLACE(TRIM(COALESCE(country_code,'')),'+','')=REPLACE(#{countryCode},'+','')
               AND phone=#{phone} AND sandbox=1 AND status='ACTIVE' AND is_deleted=0
             LIMIT 1
            """)
    Long activeDevelopmentUser(@Param("userId") Long userId,
                               @Param("countryCode") String countryCode,
                               @Param("phone") String phone);

    @Select("""
            SELECT setting_value
              FROM nx_emergency_control_setting
             WHERE setting_key=#{settingKey} AND is_deleted=0
             LIMIT 1
            """)
    String emergencyValue(@Param("settingKey") String settingKey);

    @Select("SELECT config_value FROM nx_config_item WHERE config_key='growth.trial.auto_push_killed' "
            + "AND status=1 AND is_deleted=0 LIMIT 1")
    String autoPushKilled();

    @Select("""
            SELECT id,user_id userId,claim_no claimNo,status,user_device_id userDeviceId,
                   payment_method_id paymentMethodId,device_name deviceName,duration_days durationDays,
                   daily_usdt dailyUsdt,daily_nex dailyNex,offset_cap_usdt offsetCapUsdt,
                   price_usdt priceUsdt,quota_snapshot quotaSnapshot,claimed_at claimedAt,expires_at expiresAt,
                   shadow_accrued_usdt shadowAccruedUsdt,shadow_accrued_nex shadowAccruedNex,
                   remainder_usdt remainderUsdt,discount_usdt discountUsdt,
                   settlement_amount_usdt settlementAmountUsdt,cooldown_until cooldownUntil,
                   version,cancel_reason cancelReason,closed_at closedAt,
                   COALESCE(grace_days_snapshot,7) graceDaysSnapshot,
                   COALESCE(extension_days_snapshot,3) extensionDaysSnapshot
              FROM nx_trial_claim
             WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE
            """)
    TrialRow lockTrial(@Param("userId") Long userId);

    @Select("""
            SELECT id,user_id userId,claim_no claimNo,status,user_device_id userDeviceId,
                   payment_method_id paymentMethodId,device_name deviceName,duration_days durationDays,
                   daily_usdt dailyUsdt,daily_nex dailyNex,offset_cap_usdt offsetCapUsdt,
                   price_usdt priceUsdt,quota_snapshot quotaSnapshot,claimed_at claimedAt,expires_at expiresAt,
                   shadow_accrued_usdt shadowAccruedUsdt,shadow_accrued_nex shadowAccruedNex,
                   remainder_usdt remainderUsdt,discount_usdt discountUsdt,
                   settlement_amount_usdt settlementAmountUsdt,cooldown_until cooldownUntil,
                   version,cancel_reason cancelReason,closed_at closedAt,
                   COALESCE(grace_days_snapshot,7) graceDaysSnapshot,
                   COALESCE(extension_days_snapshot,3) extensionDaysSnapshot
              FROM nx_trial_claim
             WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1
            """)
    TrialRow trial(@Param("userId") Long userId);

    @Select("""
            SELECT JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.trialClaimNo')) claimNo,
                   JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.pricingAsOf')) pricingAsOf,
                   payment_method paymentMethod, expires_at deadline, provider_expires_at providerDeadline, reason, status,
                   intent_no intentNo,paid_at paidAt,confirmed_at confirmedAt,
                   JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.productNo')) productNo,
                   JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.expectedAmountUsdt')) confirmedAmount,
                   NULLIF(JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.businessAmountUsdt')), 'null') amountUsdt,
                   JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.trialDeviceName')) deviceName,
                   JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.trialImageSku')) imageSku,
                   JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.trialImageAssetId')) imageAssetId,
                   JSON_UNQUOTE(JSON_EXTRACT(quote_json,'$.trialImageObjectKey')) imageObjectKey
              FROM nx_purchase_payment_intent
             WHERE user_id=#{userId} AND kind='TRIAL_CONVERT'
               AND receipt_json IS NULL AND refund_receipt_json IS NULL
               AND (status NOT IN ('DELIVERED','EXPIRED') OR (status='EXPIRED' AND reconciliation_status='QUERY_UNKNOWN'
                    AND reason<>'TRIAL_CHECKOUT_TIMEOUT'))
             ORDER BY created_at DESC,intent_no DESC
            """)
    List<TrialExternalPayment> openTrialExternalPayments(@Param("userId") Long userId);

    record TrialExternalPayment(String claimNo, String pricingAsOf, String paymentMethod, Instant deadline,
                                Instant providerDeadline, String reason, String status, String intentNo, Instant paidAt, Instant confirmedAt,
                                String productNo, String confirmedAmount, String amountUsdt, String deviceName,
                                String imageSku, String imageAssetId, String imageObjectKey) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public TrialExternalPayment {}

        public TrialExternalPayment(String claimNo, String pricingAsOf, String paymentMethod, Instant deadline, String reason) {
            this(claimNo, pricingAsOf, paymentMethod, deadline, null, reason, null, null,
                    null, null, null, null, null, null, null, null, null);
        }
    }

    @Select("""
            SELECT id,product_no productNo,name,tier,price_usdt priceUsdt,stock,unlock_phase unlockPhase,
                   product_type productType,inventory_mode inventoryMode,
                   estimated_daily_usdt estimatedDailyUsdt,daily_nex dailyNex,monthly_target_usdt monthlyTargetUsdt
              FROM nx_product
             WHERE product_no=#{productNo} AND is_deleted=0
               AND COALESCE(store_visible,1)=1
               AND UPPER(status) IN ('ACTIVE','ON_SALE') AND price_usdt>0
               AND (inventory_mode='UNLIMITED' OR stock>=1)
             LIMIT 1 FOR UPDATE
            """)
    ConversionProduct lockConversionProduct(@Param("productNo") String productNo);

    @Select("""
            SELECT id,product_no productNo,name,tier,price_usdt priceUsdt,stock,unlock_phase unlockPhase,
                   product_type productType,inventory_mode inventoryMode,
                   estimated_daily_usdt estimatedDailyUsdt,daily_nex dailyNex,monthly_target_usdt monthlyTargetUsdt
              FROM nx_product
             WHERE product_no=#{productNo} AND is_deleted=0
               AND COALESCE(store_visible,1)=1 AND trial_eligible=1
               AND UPPER(status) IN ('ACTIVE','ON_SALE') AND price_usdt>0
               AND inventory_mode='FINITE' AND stock>=1
             LIMIT 1 FOR UPDATE
            """)
    ConversionProduct lockTrialStartProduct(@Param("productNo") String productNo);

    @Select("""
            SELECT id,product_no productNo,name,tier,price_usdt priceUsdt,stock,unlock_phase unlockPhase,
                   product_type productType,inventory_mode inventoryMode
             FROM nx_product
             WHERE product_no=#{productNo} AND is_deleted=0
               AND COALESCE(store_visible,1)=1
               AND trial_eligible=1
               AND UPPER(status) IN ('ACTIVE','ON_SALE') AND price_usdt>0
               AND inventory_mode='FINITE' AND stock>=1
             LIMIT 1
            """)
    ConversionProduct conversionProduct(@Param("productNo") String productNo);

    @Select("""
            SELECT id,product_no productNo,name,tier,price_usdt priceUsdt,stock,unlock_phase unlockPhase,
                   product_type productType,inventory_mode inventoryMode,
                   estimated_daily_usdt estimatedDailyUsdt,daily_nex dailyNex,monthly_target_usdt monthlyTargetUsdt
              FROM nx_product
             WHERE product_no=#{productNo} AND is_deleted=0
               AND COALESCE(store_visible,1)=1
               AND UPPER(status) IN ('ACTIVE','ON_SALE') AND price_usdt>0
             LIMIT 1
            """)
    ConversionProduct catalogProduct(@Param("productNo") String productNo);

    @Select("SELECT name FROM nx_product WHERE product_no=#{productNo} LIMIT 1")
    String configuredProductName(@Param("productNo") String productNo);

    @Update("""
            UPDATE nx_product
               SET stock=CASE WHEN inventory_mode='FINITE' THEN stock-1 ELSE stock END,
                   sold_count=sold_count+1,updated_at=NOW()
             WHERE id=#{productId} AND is_deleted=0
               AND (inventory_mode='FINITE' OR UPPER(product_type)='SHARE')
               AND (inventory_mode='UNLIMITED' OR stock>=1)
            """)
    int decrementProductStock(@Param("productId") Long productId);

    @Insert("""
            INSERT INTO nx_order(user_id,order_no,product_id,quantity,order_type,item_count,
              subtotal_usdt,discount_usdt,amount_usdt,compute_points,payment_status,order_status,activation_status,
              paid_at,created_at,updated_at,is_deleted)
            VALUES(#{userId},#{orderNo},#{productId},1,'TRIAL_CONVERT',1,
              #{subtotalUsdt},#{discountUsdt},#{amountUsdt},
              (SELECT compute_points FROM nx_product WHERE id=#{productId}),
              'PAID','COMPLETED','ACTIVATED',NOW(6),NOW(),NOW(),0)
            """)
    int insertConversionOrder(@Param("userId") Long userId, @Param("orderNo") String orderNo,
                              @Param("productId") Long productId, @Param("subtotalUsdt") BigDecimal subtotalUsdt,
                              @Param("discountUsdt") BigDecimal discountUsdt, @Param("amountUsdt") BigDecimal amountUsdt);

    @Insert("""
            INSERT INTO nx_order_item(order_no,product_id,product_no,product_name,quantity,
              unit_price_usdt,line_amount_usdt,sort_order,created_at,updated_at,is_deleted)
            VALUES(#{orderNo},#{productId},#{productNo},#{productName},1,#{unitPriceUsdt},#{unitPriceUsdt},0,NOW(),NOW(),0)
            """)
    int insertConversionOrderItem(@Param("orderNo") String orderNo, @Param("productId") Long productId,
                                  @Param("productNo") String productNo, @Param("productName") String productName,
                                  @Param("unitPriceUsdt") BigDecimal unitPriceUsdt);

    @Select("""
            SELECT policy_key policyKey,current_value currentValue
              FROM nx_growth_trial_policy WHERE is_deleted=0
            """)
    List<PolicyRow> policies();

    @Select("""
            <script>
            SELECT policy_key policyKey,current_value currentValue
              FROM nx_growth_trial_policy FORCE INDEX (uk_growth_trial_policy_key)
             WHERE is_deleted=0 AND policy_key IN
             <foreach item="key" collection="keys" open="(" separator="," close=")">#{key}</foreach>
             FOR UPDATE
            </script>
            """)
    List<PolicyRow> lockStartPolicies(@Param("keys") List<String> keys);

    @Insert("""
            INSERT INTO nx_growth_trial_daily_quota(quota_date,daily_limit,claimed_count)
            VALUES(#{quotaDate},#{dailyLimit},0)
            ON DUPLICATE KEY UPDATE
                updated_at=IF(daily_limit<>VALUES(daily_limit),NOW(),updated_at),
                daily_limit=VALUES(daily_limit)
            """)
    int ensureTrialQuotaDay(@Param("quotaDate") LocalDate quotaDate, @Param("dailyLimit") int dailyLimit);

    @Select("""
            SELECT GREATEST(COALESCE((
                     SELECT CAST(current_value AS SIGNED) FROM nx_growth_trial_policy
                      WHERE policy_key='seatsLeftToday' AND is_deleted=0 LIMIT 1
                   ),0)-CAST(claimed_count AS SIGNED),0)
              FROM nx_growth_trial_daily_quota
             WHERE quota_date=#{quotaDate}
            """)
    Integer trialQuotaRemaining(@Param("quotaDate") LocalDate quotaDate);

    @Select("""
            SELECT GREATEST(CAST(daily_limit AS SIGNED)-CAST(claimed_count AS SIGNED),0)
              FROM nx_growth_trial_daily_quota WHERE quota_date=#{quotaDate} FOR UPDATE
            """)
    Integer lockedTrialQuotaRemaining(@Param("quotaDate") LocalDate quotaDate);

    @Update("""
            UPDATE nx_growth_trial_daily_quota
               SET claimed_count=claimed_count+1,updated_at=NOW()
             WHERE quota_date=#{quotaDate} AND claimed_count<daily_limit
            """)
    int consumeTrialQuota(@Param("quotaDate") LocalDate quotaDate);

    String DUE_TRIALS = """
            SELECT user_id userId,
                   claim_no claimNo,
                   CASE
                     WHEN UPPER(status)='EXTENDED' THEN expires_at
                     ELSE TIMESTAMPADD(DAY, COALESCE(grace_days_snapshot,7), expires_at)
                   END dueAt
              FROM nx_trial_claim
             WHERE is_deleted=0
               AND UPPER(status) IN ('CLAIMED','ACTIVE','GRACE','EXTENDED')
            HAVING dueAt <= NOW()
            """;

    @Select(DUE_TRIALS + " ORDER BY dueAt, claimNo LIMIT #{limit}")
    List<DueTrialRow> dueTrials(@Param("limit") int limit);

    @Select(DUE_TRIALS + """
             ORDER BY (dueAt, claimNo) <= (#{afterDueAt}, #{afterClaimNo}), dueAt, claimNo
             LIMIT #{limit}
            """)
    List<DueTrialRow> dueTrialsAfter(@Param("limit") int limit,
                                   @Param("afterDueAt") LocalDateTime afterDueAt,
                                   @Param("afterClaimNo") String afterClaimNo);

    @Select("""
            SELECT COUNT(*) FROM nx_risk_signal
             WHERE user_id=#{userId} AND signal_type='risk.trial_cycle_detected' AND is_deleted=0
            """)
    long trialCycleSignalCount(@Param("userId") Long userId);

    @Select("""
            SELECT id FROM nx_wallet_bank_card
             WHERE id=#{paymentMethodId} AND user_id=#{userId} AND is_deleted=0
               AND COALESCE(source_environment,'PRODUCTION')='PRODUCTION'
               AND UPPER(status) IN ('ACTIVE','BOUND','VERIFIED')
             LIMIT 1 FOR UPDATE
            """)
    Long lockUsablePaymentMethod(
            @Param("userId") Long userId, @Param("paymentMethodId") Long paymentMethodId);

    @Insert("""
            INSERT INTO nx_trial_claim
              (user_id,claim_no,client_request_no,status,user_device_id,payment_method_id,device_name,
               duration_days,grace_days_snapshot,extension_days_snapshot,
               daily_usdt,daily_nex,seats_left_today,offset_cap_usdt,price_usdt,
               claimed_at,expires_at,quota_snapshot,shadow_accrued_usdt,shadow_accrued_nex,
               remainder_usdt,discount_usdt,settlement_amount_usdt,cancel_reason,extended_at,
               settled_at,closed_at,cooldown_until,settlement_snapshot,version,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{claimNo},#{idempotencyKey},'ACTIVE',NULL,#{paymentMethodId},#{deviceName},
               #{durationDays},#{graceDaysSnapshot},#{extensionDaysSnapshot},
               #{dailyUsdt},#{dailyNex},0,#{offsetCapUsdt},#{priceUsdt},
               #{now},#{expiresAt},#{quotaSnapshot},0,0,0,0,0,NULL,NULL,NULL,NULL,NULL,NULL,0,NOW(),NOW(),0)
            """)
    int insertTrial(
            @Param("userId") Long userId,
            @Param("claimNo") String claimNo,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("paymentMethodId") Long paymentMethodId,
            @Param("deviceName") String deviceName,
            @Param("durationDays") int durationDays,
            @Param("graceDaysSnapshot") int graceDaysSnapshot,
            @Param("extensionDaysSnapshot") int extensionDaysSnapshot,
            @Param("dailyUsdt") BigDecimal dailyUsdt,
            @Param("dailyNex") BigDecimal dailyNex,
            @Param("offsetCapUsdt") BigDecimal offsetCapUsdt,
            @Param("priceUsdt") BigDecimal priceUsdt,
            @Param("now") LocalDateTime now,
            @Param("expiresAt") LocalDateTime expiresAt,
            @Param("quotaSnapshot") String quotaSnapshot);

    @Update("""
            UPDATE nx_trial_claim
               SET claim_no=#{claimNo},client_request_no=#{idempotencyKey},status='ACTIVE',
                   user_device_id=NULL,payment_method_id=#{paymentMethodId},device_name=#{deviceName},
                   duration_days=#{durationDays},grace_days_snapshot=#{graceDaysSnapshot},
                   extension_days_snapshot=#{extensionDaysSnapshot},daily_usdt=#{dailyUsdt},daily_nex=#{dailyNex},
                   offset_cap_usdt=#{offsetCapUsdt},price_usdt=#{priceUsdt},claimed_at=#{now},
                   expires_at=#{expiresAt},quota_snapshot=#{quotaSnapshot},shadow_accrued_usdt=0,
                   shadow_accrued_nex=0,remainder_usdt=0,settled_trial_nex=NULL,discount_usdt=0,settlement_amount_usdt=0,
                   cancel_reason=NULL,extended_at=NULL,settled_at=NULL,closed_at=NULL,cooldown_until=NULL,
                   settlement_snapshot=NULL,version=version+1,updated_at=NOW(),is_deleted=0
             WHERE id=#{id} AND version=#{version}
               AND UPPER(status) IN ('CANCELLED','FAILED')
               AND (cooldown_until IS NULL OR cooldown_until<=#{now})
            """)
    int restartTrial(
            @Param("id") Long id,
            @Param("version") long version,
            @Param("claimNo") String claimNo,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("paymentMethodId") Long paymentMethodId,
            @Param("deviceName") String deviceName,
            @Param("durationDays") int durationDays,
            @Param("graceDaysSnapshot") int graceDaysSnapshot,
            @Param("extensionDaysSnapshot") int extensionDaysSnapshot,
            @Param("dailyUsdt") BigDecimal dailyUsdt,
            @Param("dailyNex") BigDecimal dailyNex,
            @Param("offsetCapUsdt") BigDecimal offsetCapUsdt,
            @Param("priceUsdt") BigDecimal priceUsdt,
            @Param("now") LocalDateTime now,
            @Param("expiresAt") LocalDateTime expiresAt,
            @Param("quotaSnapshot") String quotaSnapshot);

    @Update("""
            UPDATE nx_trial_claim
               SET status='GRACE',version=version+1,updated_at=NOW()
             WHERE id=#{id} AND version=#{version}
               AND UPPER(status) IN ('CLAIMED','ACTIVE') AND expires_at<=#{now}
            """)
    int enterGrace(@Param("id") Long id, @Param("version") long version, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_trial_claim
               SET status='CANCELLED',shadow_accrued_usdt=0,shadow_accrued_nex=0,
                   cancel_reason=#{reason},closed_at=#{now},cooldown_until=#{cooldownUntil},
                   version=version+1,updated_at=NOW()
             WHERE id=#{id} AND version=#{version}
               AND (UPPER(status) IN ('ACTIVE','GRACE','EXTENDED')
                    OR (UPPER(status)='CLAIMED' AND #{reason} IN ('auto_end','auto_settlement_window_expired')))
            """)
    int cancelTrial(
            @Param("id") Long id,
            @Param("version") long version,
            @Param("reason") String reason,
            @Param("now") LocalDateTime now,
            @Param("cooldownUntil") LocalDateTime cooldownUntil);

    @Update("""
            UPDATE nx_trial_claim
               SET status='EXTENDED',expires_at=#{extendedExpiresAt},
                   extended_at=#{now},version=version+1,updated_at=NOW()
             WHERE id=#{id} AND version=#{version} AND UPPER(status)='GRACE'
            """)
    int extendTrial(
            @Param("id") Long id,
            @Param("version") long version,
            @Param("extendedExpiresAt") LocalDateTime extendedExpiresAt,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE nx_trial_claim
               SET status='FAILED',shadow_accrued_usdt=#{shadowUsdt},shadow_accrued_nex=#{shadowNex},
                   cancel_reason=#{reason},closed_at=#{now},cooldown_until=#{cooldownUntil},
                   version=version+1,updated_at=NOW()
             WHERE id=#{id} AND version=#{version}
               AND UPPER(status) IN ('ACTIVE','GRACE','EXTENDED')
            """)
    int failTrial(
            @Param("id") Long id,
            @Param("version") long version,
            @Param("shadowUsdt") BigDecimal shadowUsdt,
            @Param("shadowNex") BigDecimal shadowNex,
            @Param("now") LocalDateTime now,
            @Param("cooldownUntil") LocalDateTime cooldownUntil,
            @Param("reason") String reason);

    @Select("SELECT usdt_available usdt,nex_available nex FROM nx_user_wallet WHERE user_id=#{userId} AND is_deleted=0 LIMIT 1 FOR UPDATE")
    WalletRow lockWallet(@Param("userId") Long userId);

    @Update("""
            UPDATE nx_user_wallet
               SET usdt_available=usdt_available-#{chargeUsdt}+#{remainderUsdt},
                   nex_available=nex_available+#{rewardNex},
                   lifetime_earned=lifetime_earned+#{remainderUsdt}+#{rewardNex},
                   version=version+1,updated_at=NOW()
             WHERE user_id=#{userId} AND is_deleted=0 AND usdt_available>=#{chargeUsdt}
            """)
    int settleWallet(
            @Param("userId") Long userId,
            @Param("chargeUsdt") BigDecimal chargeUsdt,
            @Param("remainderUsdt") BigDecimal remainderUsdt,
            @Param("rewardNex") BigDecimal rewardNex);

    @Insert("""
            INSERT INTO nx_wallet_ledger
              (user_id,biz_no,biz_type,asset,direction,amount,balance_after,status,remark,created_at,updated_at,is_deleted)
            VALUES
              (#{userId},#{bizNo},#{bizType},#{asset},#{direction},#{amount},#{balanceAfter},'POSTED',#{remark},NOW(),NOW(),0)
            """)
    int insertLedger(
            @Param("userId") Long userId,
            @Param("bizNo") String bizNo,
            @Param("bizType") String bizType,
            @Param("asset") String asset,
            @Param("direction") String direction,
            @Param("amount") BigDecimal amount,
            @Param("balanceAfter") BigDecimal balanceAfter,
            @Param("remark") String remark);

    @Insert("""
            INSERT INTO nx_user_device
              (user_id,source_order_no,product_id,product_code,product_tier,series_code,instance_no,name,
               device_type,generation,base_power_w,price_usdt_snapshot,ownership_status,source_channel,
               status,hashrate,daily_usdt,daily_nex,purchased_at,activated_at,created_at,updated_at,is_deleted,
               gpu_model,vram_total_gb,dc_location)
            SELECT #{userId},#{sourceOrderNo},p.id,p.product_no,#{productTier},p.series_code,#{instanceNo},#{deviceName},
               #{deviceType},GREATEST(COALESCE(p.generation,1),1),
               CASE WHEN UPPER(p.product_type)='SHARE' THEN 0
                    ELSE CAST(REPLACE(REGEXP_SUBSTR(s.power_text,'[0-9][0-9,.]*'),',','') AS DECIMAL(18,6)) END,
               #{priceUsdt},'OWNED','TRIAL','ACTIVE',GREATEST(COALESCE(p.hashrate,0),0),
               GREATEST(COALESCE(p.estimated_daily_usdt,0),0),GREATEST(COALESCE(p.daily_nex,0),0),NOW(),NOW(),NOW(),NOW(),0,
               COALESCE(p.gpu_model,''),COALESCE(p.vram_total_gb,0),#{hostingCenter}
              FROM nx_product p
              LEFT JOIN nx_admin_device_sku s ON s.sku_id=p.product_no AND s.is_deleted=0
             WHERE p.id=#{productId} AND p.product_no=#{productCode} AND p.is_deleted=0
               AND (UPPER(p.product_type)='SHARE' OR (TRIM(p.gpu_model)<>'' AND p.vram_total_gb>0
               AND UPPER(TRIM(s.power_text)) REGEXP '^([0-9]{1,12}|[0-9]{1,3}(,[0-9]{3}){1,3})([.][0-9]{1,6})?[[:space:]]*(W([[:space:]]+TDP|[[:space:]]*(（(单卡额定|显卡额定合计)）|[(](单卡额定|显卡额定合计|PER-GPU RATED|COMBINED GPU RATED)[)]))?)?\\\\z'
               AND CAST(REPLACE(REGEXP_SUBSTR(s.power_text,'[0-9][0-9,.]*'),',','') AS DECIMAL(18,6))>0))
            """)
    int insertPurchasedDevice(
            @Param("userId") Long userId,
            @Param("sourceOrderNo") String sourceOrderNo,
            @Param("productId") Long productId,
            @Param("productCode") String productCode,
            @Param("productTier") String productTier,
            @Param("deviceType") String deviceType,
            @Param("instanceNo") String instanceNo,
            @Param("deviceName") String deviceName,
            @Param("priceUsdt") BigDecimal priceUsdt, @Param("hostingCenter") String hostingCenter);

    @Select("""
            SELECT i.product_no productNo,i.product_name name,d.device_type productType
              FROM nx_order o JOIN nx_order_item i ON i.order_no=o.order_no AND i.is_deleted=0
              LEFT JOIN nx_user_device d ON d.id=#{deviceId} AND d.user_id=o.user_id
             WHERE o.order_no=#{orderNo} AND o.user_id=#{userId} AND o.order_type='TRIAL_CONVERT'
             LIMIT 1
            """)
    java.util.Map<String, Object> purchasedDevice(@Param("orderNo") String orderNo, @Param("userId") Long userId,
                                                  @Param("deviceId") Long deviceId);

    @Select("SELECT id FROM nx_user_device WHERE instance_no=#{instanceNo} AND is_deleted=0 LIMIT 1")
    Long deviceIdByInstanceNo(@Param("instanceNo") String instanceNo);

    @Update("""
            UPDATE nx_trial_claim
               SET status='REDEEMED',user_device_id=#{deviceId},shadow_accrued_usdt=#{shadowUsdt},
                   shadow_accrued_nex=#{shadowNex},remainder_usdt=#{remainderUsdt},settled_trial_nex=#{settledNex},
                   discount_usdt=#{discountUsdt},
                   settlement_amount_usdt=#{chargeUsdt},settled_at=#{now},closed_at=#{now},
                   settlement_snapshot=#{snapshot},version=version+1,updated_at=NOW()
             WHERE id=#{id} AND version=#{version}
               AND UPPER(status) IN ('ACTIVE','GRACE','EXTENDED')
            """)
    int markRedeemed(
            @Param("id") Long id,
            @Param("version") long version,
            @Param("deviceId") Long deviceId,
            @Param("shadowUsdt") BigDecimal shadowUsdt,
            @Param("shadowNex") BigDecimal shadowNex,
            @Param("remainderUsdt") BigDecimal remainderUsdt,
            @Param("settledNex") BigDecimal settledNex,
            @Param("discountUsdt") BigDecimal discountUsdt,
            @Param("chargeUsdt") BigDecimal chargeUsdt,
            @Param("now") LocalDateTime now,
            @Param("snapshot") String snapshot);

    @Select("""
            SELECT COALESCE((SELECT config_value FROM nx_config_item
                              WHERE config_key='growth.phase.current' AND status=1 AND is_deleted=0 LIMIT 1),'P1') phase,
                   GREATEST(TIMESTAMPDIFF(MONTH,created_at,NOW()),0) accountAgeMonths,
                   DATE_FORMAT(created_at,'%x-W%v') cohort
              FROM nx_user WHERE id=#{userId} AND is_deleted=0 LIMIT 1
            """)
    Attribution attribution(@Param("userId") Long userId);

    @Select("SELECT settlement_snapshot FROM nx_trial_claim WHERE id=#{claimId} AND is_deleted=0")
    String settlementSnapshot(@Param("claimId") Long claimId);

    @Select("SELECT payment_status FROM nx_order WHERE order_no=#{orderNo} AND user_id=#{userId} AND is_deleted=0")
    String orderPaymentStatus(@Param("orderNo") String orderNo, @Param("userId") Long userId);

    record PolicyRow(String policyKey, String currentValue) {
    }

    record DueTrialRow(Long userId, String claimNo, LocalDateTime dueAt) {
    }

    record TrialRow(
            Long id, Long userId, String claimNo, String status, Long userDeviceId, Long paymentMethodId,
            String deviceName, Integer durationDays, BigDecimal dailyUsdt, BigDecimal dailyNex,
            BigDecimal offsetCapUsdt, BigDecimal priceUsdt, String quotaSnapshot,
            LocalDateTime claimedAt, LocalDateTime expiresAt,
            BigDecimal shadowAccruedUsdt, BigDecimal shadowAccruedNex, BigDecimal remainderUsdt,
            BigDecimal discountUsdt, BigDecimal settlementAmountUsdt, LocalDateTime cooldownUntil, Long version,
            String cancelReason, LocalDateTime closedAt, int graceDaysSnapshot, int extensionDaysSnapshot) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public TrialRow {}

        public TrialRow(
                Long id, Long userId, String claimNo, String status, Long userDeviceId, Long paymentMethodId,
                String deviceName, Integer durationDays, BigDecimal dailyUsdt, BigDecimal dailyNex,
                BigDecimal offsetCapUsdt, BigDecimal priceUsdt, String quotaSnapshot,
                LocalDateTime claimedAt, LocalDateTime expiresAt,
                BigDecimal shadowAccruedUsdt, BigDecimal shadowAccruedNex, BigDecimal remainderUsdt,
                BigDecimal discountUsdt, BigDecimal settlementAmountUsdt, LocalDateTime cooldownUntil, Long version) {
            this(id, userId, claimNo, status, userDeviceId, paymentMethodId, deviceName, durationDays,
                    dailyUsdt, dailyNex, offsetCapUsdt, priceUsdt, quotaSnapshot, claimedAt, expiresAt,
                    shadowAccruedUsdt, shadowAccruedNex, remainderUsdt, discountUsdt, settlementAmountUsdt,
                    cooldownUntil, version, null, null, 7, 3);
        }
    }

    record ConversionProduct(Long id, String productNo, String name, String tier, BigDecimal priceUsdt,
                             Integer stock, String unlockPhase, String productType, String inventoryMode,
                             BigDecimal estimatedDailyUsdt, BigDecimal dailyNex, BigDecimal monthlyTargetUsdt) {
    public ConversionProduct(Long id, String productNo, String name, String tier, BigDecimal priceUsdt,
                             Integer stock, String unlockPhase, String productType, String inventoryMode,
                             BigDecimal estimatedDailyUsdt, BigDecimal dailyNex) {
        this(id,productNo,name,tier,priceUsdt,stock,unlockPhase,productType,inventoryMode,estimatedDailyUsdt,dailyNex,null);
    }

        /** 旧 9 参形态:不携带收益的调用点(测试与历史 SQL)仍按此构造,收益视为未配置。 */
        public ConversionProduct(Long id, String productNo, String name, String tier, BigDecimal priceUsdt,
                                 Integer stock, String unlockPhase, String productType, String inventoryMode) {
            this(id, productNo, name, tier, priceUsdt, stock, unlockPhase, productType, inventoryMode, null, null);
        }

        public ConversionProduct(Long id, String productNo, String name, BigDecimal priceUsdt,
                                 Integer stock, String unlockPhase) {
            this(id, productNo, name, null, priceUsdt, stock, unlockPhase, "DEVICE", "FINITE", null, null);
        }
    }

    record WalletRow(BigDecimal usdt, BigDecimal nex) {
    }

    record Attribution(String phase, Integer accountAgeMonths, String cohort) {
    }
}
