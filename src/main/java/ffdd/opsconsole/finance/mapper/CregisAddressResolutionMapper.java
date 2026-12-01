package ffdd.opsconsole.finance.mapper;

import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CregisAddressResolutionMapper {
    String LATEST_CASE = """
            SELECT CAST(id AS CHAR) AS caseId, CAST(address_id AS CHAR) AS addressId, chain_id AS chainId,
                   outcome, confirmed_address AS confirmedAddress, evidence_reference AS evidenceReference,
                   maker_reason AS makerReason, status, CAST(maker_id AS CHAR) AS makerId,
                   CAST(checker_id AS CHAR) AS checkerId, checker_reason AS checkerReason,
                   created_at AS createdAt, checked_at AS checkedAt
              FROM nx_cregis_address_resolution_case
             WHERE project_id=#{projectId} AND address_id=#{addressId}
             ORDER BY id DESC LIMIT 1
            """;

    String POOL_ADDRESS = """
            SELECT chain_id AS chainId, state, address, user_id AS userId, creation_block AS creationBlock
              FROM nx_cregis_deposit_address
             WHERE project_id=#{projectId} AND id=#{addressId} AND purpose='WALLET_TOPUP'
            """;

    @Select(POOL_ADDRESS)
    Map<String,Object> address(@Param("projectId") long projectId, @Param("addressId") long addressId);

    @Select(POOL_ADDRESS + " FOR UPDATE")
    Map<String,Object> lockAddress(@Param("projectId") long projectId, @Param("addressId") long addressId);

    @Select(LATEST_CASE)
    Map<String,Object> latestCase(@Param("projectId") long projectId, @Param("addressId") long addressId);

    @Select(LATEST_CASE + " FOR UPDATE")
    Map<String,Object> lockLatestCase(@Param("projectId") long projectId, @Param("addressId") long addressId);

    @Insert("""
            INSERT INTO nx_cregis_address_resolution_case
              (project_id,address_id,chain_id,outcome,confirmed_address,evidence_reference,maker_reason,maker_id)
            VALUES (#{projectId},#{addressId},#{chainId},#{outcome},#{confirmedAddress},#{evidenceReference},#{reason},#{makerId})
            """)
    int insertCase(@Param("projectId") long projectId, @Param("addressId") long addressId,
                   @Param("chainId") String chainId, @Param("outcome") String outcome,
                   @Param("confirmedAddress") String confirmedAddress, @Param("evidenceReference") String evidenceReference,
                   @Param("reason") String reason, @Param("makerId") long makerId);

    @Update("""
            UPDATE nx_cregis_address_resolution_case
               SET status=#{status}, checker_id=#{checkerId}, checker_reason=#{reason}, checked_at=NOW()
             WHERE project_id=#{projectId} AND address_id=#{addressId} AND id=#{caseId}
               AND status='MAKER_DONE' AND maker_id<>#{checkerId}
            """)
    int decideCase(@Param("projectId") long projectId, @Param("addressId") long addressId,
                   @Param("caseId") long caseId, @Param("status") String status,
                   @Param("checkerId") long checkerId, @Param("reason") String reason);

    @Update("""
            UPDATE nx_cregis_deposit_address
               SET state='RESOLVED_NO_ADDRESS'
             WHERE project_id=#{projectId} AND id=#{addressId} AND purpose='WALLET_TOPUP'
               AND state='UNKNOWN' AND NULLIF(address,'') IS NULL AND user_id IS NULL
            """)
    int closeWithoutAddress(@Param("projectId") long projectId, @Param("addressId") long addressId);

    @Update("""
            UPDATE nx_cregis_deposit_address
               SET state='VERIFYING', address=#{address}, verification_block=creation_block
             WHERE project_id=#{projectId} AND id=#{addressId} AND purpose='WALLET_TOPUP'
               AND state='UNKNOWN' AND NULLIF(address,'') IS NULL AND user_id IS NULL AND creation_block IS NOT NULL
            """)
    int queueVerifiedAddress(@Param("projectId") long projectId, @Param("addressId") long addressId,
                             @Param("address") String address);
}
