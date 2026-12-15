package ffdd.opsconsole.growth.gift;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/gift-codes")
public class GiftCodeHistoryController {
    private final GiftCodeClaims claims;

    record ClaimRequest(String code) {}

    @PostMapping("/claim")
    public ApiResult<?> claim(Authentication auth, @RequestHeader("Idempotency-Key") String key,
                              @RequestBody ClaimRequest body) {
        return claims.claim(userId(auth),key,body.code());
    }

    @GetMapping("/claims")
    public ApiResult<?> history(Authentication auth, @RequestParam(required=false) String cursor,
                                @RequestParam(defaultValue="20") int limit) {
        if (RobotAppSessionService.isRobot(auth)) return ApiResult.ok(new GiftCodeClaims.Page(List.of(),null));
        return ApiResult.ok(claims.history(userId(auth),cursor,limit));
    }

    @GetMapping("/claims/attempts/{idempotencyKey}")
    public ApiResult<?> attempt(Authentication auth, @PathVariable String idempotencyKey) {
        return claims.lookup(userId(auth),idempotencyKey);
    }

    private long userId(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getDetails() instanceof Map<?,?> details)
                || !"USER".equals(details.get("subjectType")) || !auth.getName().matches("[1-9][0-9]{0,17}"))
            throw new BizException(401,"USER_AUTH_REQUIRED");
        return Long.parseLong(auth.getName());
    }
}
