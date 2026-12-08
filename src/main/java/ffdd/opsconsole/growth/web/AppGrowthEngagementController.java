package ffdd.opsconsole.growth.web;

import ffdd.opsconsole.auth.application.RobotAppSessionService;
import ffdd.opsconsole.user.application.RobotVoucherService;

import ffdd.opsconsole.growth.application.AppGrowthEngagementService;
import ffdd.opsconsole.growth.application.AppGrowthWheelService;
import ffdd.opsconsole.growth.application.AppReferralRewardService;
import ffdd.opsconsole.growth.application.RobotPointsService;
import ffdd.opsconsole.growth.application.RobotReferralRewardService;
import ffdd.opsconsole.growth.application.RobotWheelService;
import ffdd.opsconsole.growth.application.RobotEventService;
import ffdd.opsconsole.growth.application.RobotQuestService;
import ffdd.opsconsole.growth.application.RobotShareService;
import ffdd.opsconsole.growth.domain.AppReferralRewardView;
import ffdd.opsconsole.growth.domain.WelcomeGiftStatus;
import ffdd.opsconsole.shared.api.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AppGrowthEngagementController {
    private final AppGrowthEngagementService service;
    private final AppGrowthWheelService wheelService;
    private final AppReferralRewardService referralRewardService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotShareService robotShares;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotPointsService robotPoints;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotQuestService robotQuests;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotReferralRewardService robotReferrals;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotWheelService robotWheel;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RobotEventService robotEvents;

    @GetMapping("/api/app/referral-rewards")
    public ApiResult<AppReferralRewardView> referralRewards(
            @RequestParam(required = false) Integer limit,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotReferrals != null) {
            return robotReferrals.snapshot(Long.parseLong(authentication.getName()), limit);
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED")
                : referralRewardService.snapshot(userId, limit);
    }

    @GetMapping("/api/app/referral-rewards/welcome-gift")
    public ApiResult<WelcomeGiftStatus> welcomeGift(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotReferrals != null) {
            return robotReferrals.welcomeGift(Long.parseLong(authentication.getName()));
        }
        Long userId = userId(authentication);
        return userId == null ? ApiResult.fail(403, "USER_SUBJECT_REQUIRED") : referralRewardService.welcomeGift(userId);
    }

    @GetMapping("/api/quests/state")
    public ApiResult<Map<String, Object>> questState(
            @RequestParam(required = false) String locale, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotQuests != null) {
            return robotQuests.state(Long.parseLong(authentication.getName()), locale);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.questState(userId, locale);
    }

    @GetMapping("/api/events")
    public ApiResult<Map<String, Object>> eventState(
            @RequestParam(required = false) String locale, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotEvents != null) return robotEvents.state(Long.parseLong(authentication.getName()), locale);
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.eventState(userId, locale);
    }

    @GetMapping("/api/events/{eventCode}/spin/state")
    public ApiResult<Map<String, Object>> wheelState(
            @PathVariable String eventCode, Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotWheel != null) {
            return robotWheel.state(Long.parseLong(authentication.getName()), eventCode);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : wheelService.state(userId, eventCode);
    }

    @GetMapping("/api/points/state")
    public ApiResult<Map<String, Object>> pointState(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.state(Long.parseLong(authentication.getName()));
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.pointState(userId);
    }

    @GetMapping("/api/vouchers")
    public ApiResult<Map<String, Object>> voucherState(Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) return robotVouchers.state(Long.parseLong(authentication.getName()));
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.voucherState(userId);
    }

    @PostMapping("/api/vouchers/{voucherId}/popup-seen")
    public ApiResult<Map<String, Object>> voucherPopupSeen(
            @PathVariable String voucherId,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication)) return robotVouchers.popupSeen(Long.parseLong(authentication.getName()), voucherId);
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.markVoucherPopupSeen(userId, voucherId);
    }

    @PostMapping("/api/quests/{questCode}/claim")
    public ApiResult<Map<String, Object>> claimQuest(
            @PathVariable String questCode,
            @RequestBody QuestClaimRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotQuests != null) {
            return robotQuests.claim(Long.parseLong(authentication.getName()), questCode,
                    request == null ? null : request.instanceKey(), idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.claimQuest(
                userId, questCode, request == null ? null : request.instanceKey(), idempotencyKey);
    }

    @PostMapping("/api/share/event")
    public ApiResult<Map<String, Object>> recordShareEvent(
            @RequestBody(required = false) AppGrowthEngagementService.ShareEventRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotShares != null) {
            return robotShares.record(Long.parseLong(authentication.getName()), request, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.recordShareEvent(userId, request, idempotencyKey);
    }

    @PostMapping("/api/events/{eventCode}/join")
    public ApiResult<Map<String, Object>> joinEvent(
            @PathVariable String eventCode,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotEvents != null) return robotEvents.command(Long.parseLong(authentication.getName()), eventCode, "join", idempotencyKey);
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.joinEvent(userId, eventCode, idempotencyKey);
    }

    @PostMapping("/api/events/{eventCode}/claim")
    public ApiResult<Map<String, Object>> claimEvent(
            @PathVariable String eventCode,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotEvents != null) return robotEvents.command(Long.parseLong(authentication.getName()), eventCode, "claim", idempotencyKey);
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.claimEvent(userId, eventCode, idempotencyKey);
    }

    @GetMapping("/api/events/{eventCode}/commands/{operation}")
    public ApiResult<Map<String, Object>> eventCommandReceipt(
            @PathVariable String eventCode,
            @PathVariable String operation,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotEvents != null) return robotEvents.receipt(Long.parseLong(authentication.getName()), eventCode, operation, idempotencyKey);
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.eventCommandReceipt(userId, eventCode, operation, idempotencyKey);
    }

    @PostMapping("/api/events/{eventCode}/spin")
    public ApiResult<Map<String, Object>> spin(
            @PathVariable String eventCode,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotWheel != null) {
            return robotWheel.spin(Long.parseLong(authentication.getName()), eventCode, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : wheelService.spin(userId, eventCode, idempotencyKey);
    }

    @PostMapping("/api/points/sign-in")
    public ApiResult<Map<String, Object>> checkIn(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.checkIn(Long.parseLong(authentication.getName()), idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.checkIn(userId, idempotencyKey);
    }

    @PostMapping("/api/points/milestones/{milestoneId}/claim")
    public ApiResult<Map<String, Object>> claimDailyMilestone(
            @PathVariable Long milestoneId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.claim(Long.parseLong(authentication.getName()), milestoneId, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.claimDailyMilestone(userId, milestoneId, idempotencyKey);
    }

    @PostMapping("/api/points/streak-saver/use")
    public ApiResult<Map<String, Object>> useStreakSaver(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.useSaver(Long.parseLong(authentication.getName()), idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.useStreakSaver(userId, idempotencyKey);
    }

    @PostMapping("/api/points/power-ups/{powerUpId}/activate")
    public ApiResult<Map<String, Object>> activateStreakPowerUp(
            @PathVariable Long powerUpId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.activate(Long.parseLong(authentication.getName()), powerUpId, idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden()
                : service.activateStreakPowerUp(userId, powerUpId, idempotencyKey);
    }

    @PostMapping("/api/earnings/milestones/evaluate")
    public ApiResult<Map<String, Object>> evaluateEarningMilestones(
            @RequestBody(required = false) EarningMilestoneClaimRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        if (RobotAppSessionService.isRobot(authentication) && robotPoints != null) {
            return robotPoints.evaluate(Long.parseLong(authentication.getName()),
                    request == null ? null : request.milestoneId(), idempotencyKey);
        }
        Long userId = userId(authentication);
        return userId == null ? forbidden() : service.evaluateEarningMilestones(userId, idempotencyKey, request == null ? null : request.milestoneId());
    }

    @PostMapping("/api/vouchers/{voucherId}/claim")
    public ApiResult<Map<String, Object>> claimVoucher(
            @PathVariable String voucherId,
            @RequestBody(required = false) VoucherClaimRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        Long userId = userId(authentication);
        String surface = request == null ? null : request.surface();
        if (RobotAppSessionService.isRobot(authentication)) {
            return robotVouchers.claim(Long.parseLong(authentication.getName()), voucherId, surface, idempotencyKey);
        }
        return userId == null ? forbidden()
                : service.claimVoucher(userId, voucherId, surface, idempotencyKey);
    }

    private RobotVoucherService robotVouchers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRobotVouchers(RobotVoucherService robotVouchers) {
        this.robotVouchers = robotVouchers;
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getPrincipal() == null
                || !(authentication.getDetails() instanceof Map<?, ?> details)
                || !"USER".equals(String.valueOf(details.get("subjectType")))) return null;
        try {
            long value = Long.parseLong(String.valueOf(authentication.getPrincipal()));
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private ApiResult<Map<String, Object>> forbidden() {
        return ApiResult.fail(403, "USER_SUBJECT_REQUIRED");
    }

    public record EarningMilestoneClaimRequest(String milestoneId) {}

    public record QuestClaimRequest(String instanceKey) {}

    public record VoucherClaimRequest(String surface) {
    }
}
