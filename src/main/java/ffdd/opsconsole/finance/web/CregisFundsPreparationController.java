package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.finance.application.D1MakerNameService;
import ffdd.opsconsole.finance.cregis.CregisFundsPreparationService;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/finance/cregis/funds-preparation")
public class CregisFundsPreparationController {
    private static final String READ = "hasAuthority('finance_d1_read')";
    private static final String WRITE = READ + " and hasAuthority('finance_d1_channel_manage') and hasAuthority('finance_d2_withdrawal_approve')";
    private final CregisFundsPreparationService service;
    private final D1CustomerIdentityService d1Customers;
    private final D1MakerNameService makerNames;
    @GetMapping("/status") @PreAuthorize(READ)
    public ApiResult<Map<String,Object>> status(@RequestParam(defaultValue="BEP20") String network) {
        return ApiResult.ok(d1Customers.page(service.status(network), "sources"));
    }
    @GetMapping("/plans") @PreAuthorize(READ)
    public ApiResult<Map<String,Object>> plans(@RequestParam(defaultValue="BEP20") String network,
            @RequestParam(defaultValue="0") long beforeId,@RequestParam(defaultValue="20") int limit) {
        return ApiResult.ok(makerNames.page(service.plans(network,beforeId,limit), "records"));
    }
    @PostMapping("/preflight") @PreAuthorize(WRITE)
    public ApiResult<Map<String,Object>> preflight(@RequestBody Preparation request) {
        return ApiResult.ok(service.preflight(request.network(),request.kind(),request.sourceAddress(),request.amountUsdt()));
    }
    @PostMapping("/plans") @PreAuthorize(WRITE)
    public ApiResult<Map<String,Object>> create(@RequestHeader("Idempotency-Key") String key,@RequestBody Preparation request) {
        return ApiResult.ok(service.create(request.network(),key,request.kind(),request.sourceAddress(),request.amountUsdt(),request.businessReference(),request.reason()));
    }
    @PostMapping("/plans/{no}/decision") @PreAuthorize(WRITE)
    public ApiResult<Map<String,Object>> decide(@PathVariable String no,@RequestHeader("Idempotency-Key") String key,@RequestBody Decision request) {
        return ApiResult.ok(service.decide(key,no,request.expectedVersion(),request.decision(),request.reason()));
    }
    public record Preparation(String network,String kind,String sourceAddress,String amountUsdt,String businessReference,String reason) { }
    public record Decision(long expectedVersion,String decision,String reason) { }
}
