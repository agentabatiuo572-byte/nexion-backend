package ffdd.opsconsole.finance.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import ffdd.opsconsole.content.application.SupportAttachmentService;
import ffdd.opsconsole.content.application.SupportOwnershipService;
import ffdd.opsconsole.content.domain.SupportCustomerAvatar;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.finance.mapper.WithdrawalAddressLookupMapper;
import ffdd.opsconsole.finance.mapper.WithdrawalAddressLookupMapper.Match;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class WithdrawalAddressLookupService {
    private final WithdrawalAddressLookupMapper mapper;
    private final SupportOwnershipService ownership;
    private final D1CustomerIdentityService identities;

    @Transactional
    public AddressUsers lookup(String address, Integer pageNum, Integer pageSize) {
        String query = validate(address);
        int page = pageNum == null ? 1 : Math.max(pageNum, 1);
        int size = pageSize == null ? 20 : Math.min(100, Math.max(pageSize, 1));
        var matches = mapper.match(query, !query.startsWith("T"), ownership.currentCustomerOrderScope(), null,
                size, (page - 1L) * size);
        var totals = matches.get(0);
        var byUser = matches.stream().filter(match -> match.userId() != null)
                .collect(Collectors.groupingBy(Match::userId, LinkedHashMap::new, Collectors.toList()));
        var customers = identities.customers(List.copyOf(byUser.keySet()));
        var records = byUser.entrySet().stream().map(entry -> {
            var userId = entry.getKey();
            var customer = customers.get(userId);
            var userMatches = entry.getValue();
            String id = userId.toString();
            String number = "U" + "0".repeat(Math.max(0, 8 - id.length())) + id;
            String avatarRef = SupportCustomerAvatar.owned(userId, customer.avatarObjectKey())
                    ? "/api/admin/finance/withdrawals/address-users/" + id + "/avatar?address=" + query : null;
            var relations = userMatches.stream().map(match ->
                    new Relation(match.relationType(), match.network(), match.relationAt(), match.effectiveAt())).toList();
            var lastWithdrawal = userMatches.stream().filter(match -> "WITHDRAWN".equals(match.relationType()))
                    .map(Match::relationAt).max(Comparator.naturalOrder()).orElse(null);
            return new Customer(userId, number, StringUtils.hasText(customer.nickname()) ? customer.nickname() : null,
                    avatarRef, customer.supportAdvisorName(), customer.supportAdvisorAccount(), customer.supportAdvisorAlias(), relations,
                    userMatches.stream().mapToLong(Match::withdrawalCount).sum(),
                    userMatches.stream().mapToLong(Match::paidWithdrawalCount).sum(), lastWithdrawal);
        }).toList();
        var counts = new Counts(totals.currentCount(), totals.previousCount(), totals.withdrawnCount());
        return new AddressUsers(query, totals.networks() == null ? List.of() : List.of(totals.networks().split(",")),
                totals.userCount(), counts, records, totals.userCount(), page, size);
    }

    @Transactional
    public SupportAttachmentService.Content avatar(Long userId, String address) {
        String query = validate(address);
        var matches = mapper.match(query, !query.startsWith("T"), ownership.currentCustomerOrderScope(), userId, 1, 0);
        if (matches.get(0).userCount() == 0) throw new BizException(404, "CUSTOMER_AVATAR_NOT_FOUND");
        return identities.avatar(userId);
    }

    private static String validate(String address) {
        String query = address == null ? "" : address.trim();
        // Search accepts the complete Base58 form, including a case-altered address that simply has no matches.
        if (!CregisNetwork.ERC20.validAddress(query) && !query.matches("T[1-9A-HJ-NP-Za-km-z]{33}")) {
            throw new BizException(422, "WITHDRAWAL_ADDRESS_INVALID");
        }
        return query;
    }

    public record AddressUsers(String address, List<String> networks, long userCount, Counts counts,
                               List<Customer> records, long total, int pageNum, int pageSize) { }

    public record Counts(long current, long previous, long withdrawn) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Customer(Long userId, String userNo, String nickname, String avatarRef, String supportAdvisorName,
                           String supportAdvisorAccount, String supportAdvisorAlias, List<Relation> relations, long withdrawalCount,
                           long paidWithdrawalCount, LocalDateTime lastWithdrawalAt) { }

    public record Relation(String type, String network, LocalDateTime at,
                           @JsonInclude(JsonInclude.Include.NON_NULL) LocalDateTime effectiveAt) { }
}
