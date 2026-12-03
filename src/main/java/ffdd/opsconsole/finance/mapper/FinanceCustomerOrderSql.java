package ffdd.opsconsole.finance.mapper;

import ffdd.opsconsole.content.mapper.SupportBindingMapper;

final class FinanceCustomerOrderSql {
    static final String START = "<if test='scope != null or advisorAdminId != null'>"
            + " AND EXISTS (SELECT 1 FROM nx_user scope_customer WHERE scope_customer.id=";
    static final String END = SupportBindingMapper.CUSTOMER_ORDER_SCOPE_PREDICATE
            + SupportBindingMapper.CUSTOMER_ORDER_ADVISOR_PREDICATE + ")</if> ";

    static final String CREATED_AT =
            "<if test='date.fromInclusive != null'>AND created_at &gt;= #{date.fromInclusive}</if> "
            + "<if test='date.toExclusive != null'>AND created_at &lt; #{date.toExclusive}</if> ";

    private FinanceCustomerOrderSql() {}
}
