package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.content.domain.SupportGroupFacts.ReadScope;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WithdrawalAddressLookupMapper {
    // Address columns have case-insensitive indexes. Refine the indexed match to avoid
    // treating different Base58 letters or collation-equivalent characters as equal.
    String INDEXED_MATCH = " = #{address} AND CAST(CASE WHEN #{evm} THEN LOWER(";
    String EXACT_MATCH = ") ELSE ";
    String EXACT_VALUE = " END AS BINARY) = CAST(CASE WHEN #{evm} THEN LOWER(#{address}) ELSE #{address} END AS BINARY)";
    String NETWORKS = """
            IN <choose><when test="evm">('USDT-BEP20', 'USDT-ERC20')</when>
                       <otherwise>('USDT-TRC20')</otherwise></choose>
            """;

    @Select("""
            <script>
            WITH current_bindings AS (
                SELECT p.user_id, p.network, p.updated_at relationAt, p.effective_at effectiveAt
                FROM nx_user_payout_address p
                WHERE p.address
            """ + INDEXED_MATCH + "p.address" + EXACT_MATCH + "p.address" + EXACT_VALUE + """
                AND p.is_deleted=0 AND p.status='ACTIVE' AND p.network
            """ + NETWORKS + """
            ), historical_bindings AS (
                SELECT h.user_id, h.network, h.created_at relationAt
                FROM nx_user_payout_address_history h
                WHERE h.previous_address
            """ + INDEXED_MATCH + "h.previous_address" + EXACT_MATCH + "h.previous_address" + EXACT_VALUE + """
                AND h.network
            """ + NETWORKS + """
                UNION ALL
                SELECT h.user_id, h.network, h.created_at relationAt
                FROM nx_user_payout_address_history h
                WHERE h.new_address
            """ + INDEXED_MATCH + "h.new_address" + EXACT_MATCH + "h.new_address" + EXACT_VALUE + """
                AND h.network
            """ + NETWORKS + """
            ), address_relations AS (
                SELECT c.user_id, c.network, 'CURRENT' relationType, c.relationAt, c.effectiveAt,
                       0 withdrawalCount, 0 paidWithdrawalCount
                FROM current_bindings c
                UNION ALL
                SELECT h.user_id, h.network, 'PREVIOUS', MAX(h.relationAt), NULL, 0, 0
                FROM historical_bindings h
                WHERE NOT EXISTS (
                    SELECT 1 FROM current_bindings c WHERE c.user_id=h.user_id AND c.network=h.network
                )
                GROUP BY h.user_id, h.network
                UNION ALL
                SELECT w.user_id, w.chain, 'WITHDRAWN', MAX(w.created_at), NULL, COUNT(*),
                       SUM(CASE WHEN w.status IN ('CONFIRMED', 'SUCCESS') THEN 1 ELSE 0 END)
                FROM nx_withdrawal_order w
                WHERE w.target_address
            """ + INDEXED_MATCH + "w.target_address" + EXACT_MATCH + "w.target_address" + EXACT_VALUE + """
                AND w.is_deleted=0 AND w.chain
            """ + NETWORKS + """
                GROUP BY w.user_id, w.chain
            ), visible_customers AS (
                SELECT scope_customer.id user_id, MAX(r.relationAt) lastRelationAt
                FROM address_relations r
                JOIN nx_user scope_customer ON scope_customer.id=r.user_id
                WHERE scope_customer.is_deleted=0 AND scope_customer.sandbox=0
                <if test="userId != null">AND scope_customer.id=#{userId}</if>
            """ + SupportBindingMapper.CUSTOMER_ORDER_SCOPE_PREDICATE + """
                GROUP BY scope_customer.id
            ), totals AS (
                SELECT COUNT(DISTINCT r.user_id) userCount,
                       COUNT(DISTINCT CASE WHEN r.relationType='CURRENT' THEN r.user_id END) currentCount,
                       COUNT(DISTINCT CASE WHEN r.relationType='PREVIOUS' THEN r.user_id END) previousCount,
                       COUNT(DISTINCT CASE WHEN r.relationType='WITHDRAWN' THEN r.user_id END) withdrawnCount,
                       GROUP_CONCAT(DISTINCT r.network ORDER BY r.network) networks
                FROM visible_customers v JOIN address_relations r ON r.user_id=v.user_id
            ), customer_page AS (
                SELECT user_id, lastRelationAt FROM visible_customers
                ORDER BY lastRelationAt DESC, user_id DESC LIMIT #{limit} OFFSET #{offset}
            )
            SELECT t.userCount, t.currentCount, t.previousCount, t.withdrawnCount, t.networks,
                   r.user_id userId, r.network, r.relationType, r.relationAt, r.effectiveAt,
                   r.withdrawalCount, r.paidWithdrawalCount
            FROM totals t
            LEFT JOIN customer_page p ON TRUE
            LEFT JOIN address_relations r ON r.user_id=p.user_id
            ORDER BY p.lastRelationAt DESC, p.user_id DESC, r.relationAt DESC, r.relationType, r.network
            </script>
            """)
    List<Match> match(@Param("address") String address, @Param("evm") boolean evm, @Param("scope") ReadScope scope,
                      @Param("userId") Long userId, @Param("limit") int limit, @Param("offset") long offset);

    record Match(long userCount, long currentCount, long previousCount, long withdrawnCount, String networks,
                 Long userId, String network, String relationType, LocalDateTime relationAt, LocalDateTime effectiveAt,
                 Long withdrawalCount, Long paidWithdrawalCount) { }
}
