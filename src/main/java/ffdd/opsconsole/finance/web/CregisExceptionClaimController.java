package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.finance.application.D1MakerNameService;
import ffdd.opsconsole.finance.cregis.CregisExceptionClaimService;
import ffdd.opsconsole.finance.cregis.CregisExceptionOwnershipService;
import ffdd.opsconsole.finance.cregis.CregisExceptionAdminGuard;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import static ffdd.opsconsole.promotion.domain.PromotionValues.hash;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/admin/finance/cregis")
public class CregisExceptionClaimController {
    private final CregisExceptionClaimService claims;
    private final CregisExceptionOwnershipService ownership;
    private final CregisExceptionAdminGuard admins;
    private final AdminIdempotencyService commands;
    private final D1CustomerIdentityService d1Customers;
    private final D1MakerNameService makerNames;
    @PostMapping("/exception-ownership/challenges")
    @PreAuthorize("hasAuthority('finance_d1_read') and hasAuthority('finance_d1_channel_manage')")
    public ApiResult<CregisExceptionOwnershipService.Challenge> challenge(@RequestBody ChallengeRequest r,
            @RequestHeader(value="Idempotency-Key",required=false) String key) {
        long actor=admins.require(true);
        return ApiResult.ok(commands.executeRetained("CREGIS_OWNERSHIP_CHALLENGE:"+actor,key,hash(r),
                CregisExceptionOwnershipService.Challenge.class,
                ()->ownership.prepare(new CregisExceptionOwnershipService.SourceRef(r.sourceType(),id(r.sourceId())),
                r.action(),r.targetUserId()==null?null:id(r.targetUserId()))));
    }
    @GetMapping("/exception-claims")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView("records.*:targetUserId")
    public ApiResult<Map<String,Object>> page(@RequestParam(defaultValue="0") long beforeId,@RequestParam(defaultValue="20") int limit) {
        var page = d1Customers.pageBy(claims.page(beforeId,limit), "targetUserId", "records");
        return ApiResult.ok(makerNames.page(page, "records"));
    }
    @PostMapping("/exception-claims/preview")
    @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView(":targetUserId")
    public ApiResult<Map<String,Object>> preview(@RequestBody ClaimRequest r) {
        return ApiResult.ok(d1Customers.detail(claims.preview(r.challengeId(),r.signature(),id(r.targetUserId())),
                "targetUserId"));
    }
    @PostMapping("/exception-claims")
    @PreAuthorize("hasAuthority('finance_d1_read') and hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String,Object>> propose(@RequestHeader("Idempotency-Key") String key,@RequestBody ClaimRequest r) {
        return ApiResult.ok(claims.propose(key,r.challengeId(),r.signature(),id(r.targetUserId()),r.evidenceHash(),r.reason()));
    }
    @PostMapping("/exception-claims/{caseId}/decision")
    @PreAuthorize("hasAuthority('finance_d1_read') and hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Map<String,Object>> decide(@RequestHeader("Idempotency-Key") String key,@PathVariable String caseId,@RequestBody Decision r) {
        return ApiResult.ok(claims.decide(key,id(caseId),r.expectedVersion(),r.decision(),r.reason()));
    }
    private static long id(String id) {
        try {if(id!=null && id.matches("[1-9][0-9]{0,18}"))return Long.parseLong(id);}catch(NumberFormatException ignored){}
        throw new BizException(422,"CREGIS_EXCEPTION_REQUEST_INVALID");
    }
    public record ChallengeRequest(String sourceType,String sourceId,String action,String targetUserId) { }
    public record ClaimRequest(String challengeId,String signature,String targetUserId,String evidenceHash,String reason) { }
    public record Decision(long expectedVersion,String decision,String reason) { }
}
