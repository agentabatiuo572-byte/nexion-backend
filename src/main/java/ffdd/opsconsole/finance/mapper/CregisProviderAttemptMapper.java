package ffdd.opsconsole.finance.mapper;

import java.math.BigDecimal;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CregisProviderAttemptMapper {
    String COLUMNS = """
            withdrawal_no withdrawalNo, payout_attempt_no payoutAttemptNo,
            provider_request_key providerRequestKey, provider_cid providerCid,
            chain, target_address targetAddress, net_receive netReceive
            """;

    String BY_PROVIDER_KEY_SQL = "SELECT " + COLUMNS + " FROM nx_withdrawal_cregis_attempt WHERE provider_request_key=#{key}";

    @Select(BY_PROVIDER_KEY_SQL)
    ProviderAttempt byProviderKey(@Param("key") String key);

    @Select("SELECT " + COLUMNS + " FROM nx_withdrawal_cregis_attempt WHERE withdrawal_no=#{withdrawalNo} AND payout_attempt_no=#{attemptNo}")
    ProviderAttempt byWithdrawalAttempt(@Param("withdrawalNo") String withdrawalNo, @Param("attemptNo") int attemptNo);

    @Select("SELECT " + COLUMNS + " FROM nx_withdrawal_cregis_attempt WHERE withdrawal_no=#{withdrawalNo} AND payout_attempt_no=#{attemptNo} FOR UPDATE")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    ProviderAttempt lockByWithdrawalAttempt(@Param("withdrawalNo") String withdrawalNo, @Param("attemptNo") int attemptNo);

    @Insert("""
            INSERT INTO nx_withdrawal_cregis_attempt
                (withdrawal_no,payout_attempt_no,provider_request_key,chain,target_address,net_receive)
            VALUES (#{payout.withdrawalNo},#{payout.payoutAttemptNo},#{payout.providerIdempotencyKey},
                    #{payout.chain},#{payout.targetAddress},#{payout.netReceive})
            ON DUPLICATE KEY UPDATE created_at=created_at
            """)
    void register(@Param("payout") WithdrawalPayoutMapper.PayoutRow payout);

    @Update("""
            UPDATE nx_withdrawal_cregis_attempt SET provider_cid=#{cid}
             WHERE withdrawal_no=#{payout.withdrawalNo} AND payout_attempt_no=#{payout.payoutAttemptNo}
               AND provider_request_key=#{payout.providerIdempotencyKey} AND provider_cid IS NULL
            """)
    int attachCid(@Param("payout") WithdrawalPayoutMapper.PayoutRow payout, @Param("cid") long cid);

    record ProviderAttempt(String withdrawalNo, int payoutAttemptNo, String providerRequestKey, Long providerCid,
                           String chain, String targetAddress, BigDecimal netReceive) {
        public boolean matches(WithdrawalPayoutMapper.PayoutRow payout) {
            return withdrawalNo.equals(payout.withdrawalNo()) && payoutAttemptNo == payout.payoutAttemptNo()
                    && providerRequestKey.equals(payout.providerIdempotencyKey()) && chain.equals(payout.chain())
                    && targetAddress.equals(payout.targetAddress()) && payout.netReceive() != null
                    && netReceive.compareTo(payout.netReceive()) == 0;
        }
    }
}
