package ffdd.opsconsole.growth.gift;

import ffdd.opsconsole.growth.gift.GiftCodeOperations.Action;
import ffdd.opsconsole.growth.gift.GiftCodeOperations.Request;
import ffdd.opsconsole.platform.application.OpsAuditCenterService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/growth/gift-codes")
public class GiftCodeAdminController {
    private final GiftCodeQueries queries;
    private final GiftCodeOperations operations;
    private final GiftTrialProducts products;
    private final OpsAuditCenterService approvals;

    record Create(Map<String,Object> values, String reason) {}
    record Reason(String reason) {}
    record Plain(String purpose, String reason) {}
    record Export(Long segment, String mode, String reason) {}

    @GetMapping("/batches")
    @PreAuthorize("hasAuthority('growth_h6_gift_read')")
    public ApiResult<?> list(@RequestParam(required=false) String group, @RequestParam(required=false) String state,
                             @RequestParam(required=false) String batchId,
                             @RequestParam(defaultValue="1") int pageNum, @RequestParam(defaultValue="20") int pageSize) {
        return ApiResult.ok(queries.batches(group,state,batchId,pageNum,pageSize));
    }

    @GetMapping("/proposals/{proposalId}")
    @PreAuthorize("hasAuthority('platform_a2_read')")
    public ApiResult<?> proposal(@PathVariable String proposalId) {
        GiftCodeBatches.require("platform_a2_read");
        return ApiResult.ok(Map.of("operationCode","h6_gift_code_batch","giftCodeBatch",queries.proposal(proposalId)));
    }

    @GetMapping("/batches/{batchId}")
    @PreAuthorize("hasAuthority('growth_h6_gift_read')")
    public ApiResult<?> detail(@PathVariable String batchId) {
        return ApiResult.ok(queries.batch(batchId));
    }

    @GetMapping("/batches/{batchId}/codes")
    @PreAuthorize("hasAuthority('growth_h6_gift_read')")
    public ApiResult<?> codes(@PathVariable String batchId, @RequestParam(defaultValue="1") long fromSerial,
                              @RequestParam(defaultValue="20") int limit) {
        return ApiResult.ok(Map.of("items",queries.codes(batchId,fromSerial,limit)));
    }

    @GetMapping("/claims")
    @PreAuthorize("hasAuthority('growth_h6_gift_read')")
    public ApiResult<?> claims(@RequestParam(required=false) String batchId, @RequestParam(required=false) String userKey,
                               @RequestParam(defaultValue="1") int pageNum, @RequestParam(defaultValue="20") int pageSize) {
        return ApiResult.ok(queries.claims(batchId,userKey,pageNum,pageSize));
    }

    @GetMapping("/trial-products")
    @PreAuthorize("hasAuthority('growth_h6_gift_submit')")
    public ApiResult<?> available() {
        GiftCodeBatches.require(GiftCodeBatches.SUBMIT);
        return ApiResult.ok(Map.of("items",products.available().stream().map(product -> Map.of(
                "productNo",product.productNo(),"name",product.name(),"productType",product.productType(),
                "dailyUvt",product.dailyUvt().toPlainString(),"stock",product.stock(),
                "dailyEstimateUsdt",product.dailyEstimate().toPlainString())).toList()));
    }

    @PostMapping("/batches")
    @PreAuthorize("hasAuthority('growth_h6_gift_submit') and hasAuthority('platform_a2_proposal_create')")
    public ApiResult<?> create(@RequestHeader("Idempotency-Key") String key, @RequestBody Create body) {
        var proposal = GiftCodeBatches.proposal(key,body.values(),body.reason());
        var result = approvals.createProposal(key,proposal);
        if (result.getCode() != 0) return result;
        return ApiResult.ok(Map.of("batchId",proposal.obj(),"proposalId",result.getData().id()));
    }

    @PostMapping("/batches/{batchId}/codes/{serial}/plaintext")
    @PreAuthorize("hasAnyAuthority('gift_h6_view','gift_h6_copy')")
    public ResponseEntity<?> reveal(@PathVariable String batchId, @PathVariable long serial,
                                    @RequestHeader("Idempotency-Key") String key, @RequestBody Plain body) {
        Action purpose = switch (String.valueOf(body.purpose())) {
            case "VIEW" -> Action.VIEW;
            case "COPY" -> Action.COPY;
            default -> throw new BizException(422,"GIFT_CODE_PURPOSE_INVALID");
        };
        var result = operations.execute(new Request(purpose,batchId,serial,null,"FULL",body.reason()),key);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResult.ok(result.data()));
    }

    @PostMapping("/batches/{batchId}/exports")
    @PreAuthorize("hasAuthority('gift_h6_export')")
    public ResponseEntity<byte[]> export(@PathVariable String batchId, @RequestHeader("Idempotency-Key") String key,
                                          @RequestBody Export body) {
        var result = operations.execute(new Request(Action.EXPORT,batchId,null,body.segment(),body.mode(),body.reason()),key);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header("Content-Disposition","attachment; filename=\"gift-codes-" + result.range() + ".csv\"")
                .header("X-Recorded-At",result.data().get("recordedAt").toString())
                .header("X-Export-Mode",body.mode()).header("X-Export-Range",result.range()).body(result.csv());
    }

    @PostMapping("/batches/{batchId}/retry")
    @PreAuthorize("hasAuthority('gift_h6_retry')")
    public ApiResult<?> retry(@PathVariable String batchId, @RequestHeader("Idempotency-Key") String key,
                              @RequestBody Reason body) {
        return ApiResult.ok(operations.execute(new Request(Action.RETRY,batchId,null,null,"BATCH",body.reason()),key).data());
    }

    @PostMapping({"/batches/{batchId}/void","/batches/{batchId}/codes/{serial}/void"})
    @PreAuthorize("hasAuthority('gift_h6_void')")
    public ApiResult<?> invalidate(@PathVariable String batchId, @PathVariable(required=false) Long serial,
                                   @RequestHeader("Idempotency-Key") String key, @RequestBody Reason body) {
        return ApiResult.ok(operations.execute(new Request(Action.VOID,batchId,serial,null,
                serial == null ? "BATCH" : "SINGLE",body.reason()),key).data());
    }
}
