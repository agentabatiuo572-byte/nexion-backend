package ffdd.opsconsole.shared.customer;

/** Used only in customer lists and their pagination counts, after the existing scope conditions. */
public final class CustomerPhoneSql {
    private CustomerPhoneSql() {}

    public static final String BIND =
            "<bind name='customerPhone' value='@ffdd.opsconsole.shared.customer.CustomerPhoneFilter@current()'/>\n";

    public static final String FILTER_START = BIND + """
            <if test='customerPhone != null'>
              AND
            """;

    private static final String MATCH = """
              IN (
                SELECT CAST(#{customerPhone.id,jdbcType=BIGINT} AS SIGNED)
                <if test='customerPhone.digits != null'>
                UNION ALL
                SELECT candidate.id
                  FROM nx_user candidate
                 WHERE candidate.is_deleted = 0 AND COALESCE(candidate.sandbox, 0) = 0
                        AND (
                          (REPLACE(TRIM(candidate.country_code),' ','') IN ('84','+84')
                            AND candidate.phone REGEXP '^0?[35789][0-9]{8}$'
                            AND (candidate.phone = #{customerPhone.digits}
                                 OR RIGHT(candidate.phone, 9) = #{customerPhone.digits}
                                 OR CONCAT('0', RIGHT(candidate.phone, 9)) = #{customerPhone.digits}
                                 OR CONCAT('84', RIGHT(candidate.phone, 9)) = #{customerPhone.digits}
                                 OR RIGHT(candidate.phone, CHAR_LENGTH(#{customerPhone.digits})) = #{customerPhone.digits}))
                          OR (REPLACE(TRIM(candidate.country_code),' ','') IN ('86','+86')
                            AND candidate.phone REGEXP '^1[3-9][0-9]{9}$'
                            AND (candidate.phone = #{customerPhone.digits}
                                 OR CONCAT('86', candidate.phone) = #{customerPhone.digits}
                                 OR RIGHT(candidate.phone, CHAR_LENGTH(#{customerPhone.digits})) = #{customerPhone.digits}))
                        )
                </if>
              )
            """;

    public static final String FILTER_END = MATCH + "</if>\n";

    public static final String PROFILE_FILTER = FILTER_START + "(u.id" + MATCH + """
              <if test='customerPhone.legacyName != null'>
              OR u.nickname LIKE CONCAT('%', #{customerPhone.legacyName}, '%')
              OR u.referral_code LIKE CONCAT('%', #{customerPhone.legacyName}, '%')
              </if>
              )
            </if>
            """;
}
