package ffdd.opsconsole.finance.web;

import ffdd.opsconsole.shared.customer.CustomerPhoneView;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.finance.application.D1CustomerIdentityService;
import ffdd.opsconsole.finance.application.D1MakerNameService;
import ffdd.opsconsole.finance.cregis.CregisReorgResolutionService;
import ffdd.opsconsole.finance.cregis.CregisReorgResolutionService.*;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping(OpsAdminApi.ADMIN_PREFIX+"/finance/cregis/reorg")
public class OpsCregisReorgController {
    private final CregisReorgResolutionService service;
    private final D1CustomerIdentityService d1Customers;
    private final D1MakerNameService makerNames;
    @GetMapping("/incidents") @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView("records.*:userId")
    public ApiResult<Map<String,Object>> incidents(@RequestParam(defaultValue="0") long beforeId,@RequestParam(defaultValue="20") int limit){
        return ApiResult.ok(d1Customers.page(service.incidents(beforeId,limit), "records"));}
    @GetMapping("/proposals") @PreAuthorize("hasAuthority('finance_d1_read')")
    @CustomerPhoneView("records.*:userId")
    public ApiResult<Map<String,Object>> proposals(@RequestParam(defaultValue="0") long beforeId,@RequestParam(defaultValue="20") int limit){
        var page = d1Customers.page(service.proposals(beforeId,limit), "records");
        return ApiResult.ok(makerNames.page(page, "records"));}
    @GetMapping("/incidents/{id}/evidence") @PreAuthorize("hasAuthority('finance_d1_read')")
    public ApiResult<Map<String,Object>> evidence(@PathVariable long id,@RequestParam Action action){return ApiResult.ok(service.evidence(id,action));}
    @PostMapping("/incidents/{id}/proposals") @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Result> propose(@PathVariable long id,@RequestHeader("Idempotency-Key") String key,@RequestBody Proposal request){return ApiResult.ok(service.propose(id,key,request));}
    @PostMapping("/proposals/{id}/decision") @PreAuthorize("hasAuthority('finance_d1_channel_manage')")
    public ApiResult<Result> decide(@PathVariable long id,@RequestHeader("Idempotency-Key") String key,@RequestBody Decision request){return ApiResult.ok(service.decide(id,key,request));}
}
