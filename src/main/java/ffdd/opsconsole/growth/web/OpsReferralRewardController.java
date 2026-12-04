package ffdd.opsconsole.growth.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.growth.application.OpsReferralRewardService;
import ffdd.opsconsole.growth.dto.ReferralRewardParamUpdateRequest;
import ffdd.opsconsole.growth.dto.ReferralSettlementRunRequest;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/growth/referral-rewards")
@RequiredArgsConstructor
public class OpsReferralRewardController {
    private final OpsReferralRewardService service;
    private final ObjectMapper objectMapper;

    @GetMapping
    @PreAuthorize("hasAuthority('growth_h8_read')")
    public ApiResult<Map<String, Object>> overview(
            @RequestParam(required = false) Long cursor,
            @RequestParam(required = false, defaultValue = "20") Integer pageSize) {
        return ApiResult.ok(service.overview(cursor, pageSize));
    }

    @GetMapping("/settlements/eligibility")
    @PreAuthorize("hasAuthority('growth_h8_read')")
    public ApiResult<Map<String, Object>> settlementEligibility(
            @RequestParam Long invitedUserId) {
        return ApiResult.ok(service.settlementEligibility(invitedUserId));
    }

    @PatchMapping("/params/{paramKey}")
    @PreAuthorize("hasAuthority('growth_h8_write')")
    public ApiResult<Map<String, Object>> updateParam(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String key,
            @PathVariable String paramKey, @RequestBody JsonNode body) {
        if (OpsReferralRewardService.isDelayParam(paramKey) && !body.path("value").isTextual()) {
            throw new BizException(422, "REFERRAL_REWARD_AMOUNT_INVALID");
        }
        try {
            return ApiResult.ok(service.updateParam(paramKey, key, objectMapper.treeToValue(body, ReferralRewardParamUpdateRequest.class)));
        } catch (JsonProcessingException ex) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
    }

    @PostMapping("/settlements/run")
    @PreAuthorize("hasAuthority('growth_h8_settle')")
    public ApiResult<Map<String, Object>> runSettlements(
            @RequestHeader(value = OpsAdminApi.IDEMPOTENCY_KEY_HEADER, required = false) String key,
            @RequestBody ReferralSettlementRunRequest request) {
        return ApiResult.ok(service.runSettlements(key, request));
    }
}
