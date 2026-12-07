package ffdd.opsconsole.user.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.auth.application.AdminMfaProperties;
import ffdd.opsconsole.auth.application.AppUserAvatarImageService;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.idempotency.AdminCommandBusinessRejection;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAccountService.ChangeBalance;
import ffdd.opsconsole.user.application.RobotAccountService.ChangePasswords;
import ffdd.opsconsole.user.application.RobotAccountService.ChangeProfile;
import ffdd.opsconsole.user.application.RobotAccountService.CreateAccount;
import ffdd.opsconsole.user.application.RobotAccountService.TeamStatus;
import ffdd.opsconsole.user.application.RobotAmbassadorService;
import ffdd.opsconsole.user.application.RobotPayoutService;
import ffdd.opsconsole.user.application.RobotDeviceService;
import ffdd.opsconsole.user.application.RobotOrderService;
import ffdd.opsconsole.user.application.RobotRankService;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequestMapping(OpsAdminApi.ADMIN_PREFIX + "/users/robots")
@RequiredArgsConstructor
public class RobotAccountController {
    private static final String READ = "hasAuthority('user_c7_read')";
    private static final String WRITE = "hasAuthority('user_c7_write')";
    private static final String KEY = OpsAdminApi.IDEMPOTENCY_KEY_HEADER;

    private final RobotAccountService robots;
    private final RobotAmbassadorService ambassadors;
    private final RobotPayoutService payouts;
    private final RobotDeviceService devices;
    private final RobotOrderService purchases;
    private final RobotRankService ranks;
    private final AdminIdempotencyService idempotency;
    private final AdminMfaProperties credentialProperties;
    private final FinanceSensitiveDataCipher secrets;
    private final ObjectMapper json;

    public record OperationNote(String operationNote) {}
    public record Rank(String rank, String operationNote) {}
    public record Sponsor(Long sponsorUserId, String operationNote) {}
    public record SupportAgent(Long supportAgentId, String operationNote) {}
    public record Leg(long memberUserId, String leg, String operationNote) {}
    public record Address(String address, String operationNote) {}
    public record BankCard(String accountName, String accountNo, String operationNote) {
        @Override public String toString() { return "BankCard[account redacted]"; }
    }

    @GetMapping
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> list(
            @RequestParam(required = false) String keyword, @RequestParam(required = false) String tag,
            @RequestParam(required = false) String status, @RequestParam(required = false) String rank,
            @RequestParam(required = false) Long supportAgentId, @RequestParam(defaultValue = "false") boolean phoneNotice,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize) {
        var page = robots.list(keyword, tag, status, rank, supportAgentId, phoneNotice, pageNum, pageSize);
        return ApiResult.ok(Map.of("total", page.getTotal(), "pageNum", page.getPageNum(), "pageSize", page.getPageSize(),
                "records", page.getRecords(), "phoneNoticeCount", robots.phoneNoticeCount()));
    }

    @PostMapping("/{userId}/phone-notice/ack")
    @PreAuthorize(WRITE)
    public ApiResult<Map<String, Object>> acknowledgePhoneNotice(@PathVariable long userId) {
        var detail = robots.acknowledgePhoneNotice(userId, mayRead());
        if (!mayRead()) {
            detail.remove("phoneFull");
            detail.remove("phoneNotice");
        }
        return ApiResult.ok(detail);
    }

    @GetMapping("/{userKey}")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> detail(@PathVariable String userKey) {
        if (!userKey.matches("[Uu]?0*[1-9][0-9]{0,17}")) throw new BizException(404, "ROBOT_NOT_FOUND");
        long userId = Long.parseLong(userKey.replaceFirst("^[Uu]", ""));
        return ApiResult.ok(robots.detail(userId, true));
    }

    @GetMapping("/options")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> options() {
        return ApiResult.ok(devices.options());
    }

    @GetMapping("/pending/counts")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Long>> pendingCounts() {
        return ApiResult.ok(Map.of("withdrawals", payouts.pendingCount(), "ambassadorApplications", ambassadors.pendingCount()));
    }

    @GetMapping("/{userId}/ambassador-applications")
    @PreAuthorize(READ)
    public ApiResult<Map<String, List<Map<String, Object>>>> ambassadorApplications(@PathVariable long userId) {
        return ApiResult.ok(Map.of("records", ambassadors.applications(userId)));
    }

    @GetMapping("/ambassador-applications/pending")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> pendingAmbassadors(
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(ambassadors.pending(pageNum, pageSize));
    }

    @PostMapping("/ambassador-applications/{applicationId}/approve")
    @PreAuthorize(WRITE)
    public ApiResult<?> approveAmbassador(@PathVariable long applicationId, @RequestHeader(KEY) String key,
                                          @RequestBody(required = false) OperationNote request) {
        return command("AMBASSADOR_APPROVE", applicationId, key, request, () ->
                ambassadors.decide(applicationId, true, request == null ? null : request.operationNote(), key));
    }

    @PostMapping("/ambassador-applications/{applicationId}/reject")
    @PreAuthorize(WRITE)
    public ApiResult<?> rejectAmbassador(@PathVariable long applicationId, @RequestHeader(KEY) String key,
                                         @RequestBody(required = false) OperationNote request) {
        return command("AMBASSADOR_REJECT", applicationId, key, request, () ->
                ambassadors.decide(applicationId, false, request == null ? null : request.operationNote(), key));
    }

    @GetMapping("/{userId}/devices")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> devices(@PathVariable long userId,
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(devices.devices(userId, pageNum, pageSize));
    }

    @GetMapping("/{userId}/orders")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> orders(@PathVariable long userId,
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(devices.orders(userId, pageNum, pageSize));
    }

    @PostMapping("/{userId}/orders/{orderNo}/refund")
    @PreAuthorize(WRITE)
    public ApiResult<?> refund(@PathVariable long userId, @PathVariable String orderNo,
                               @RequestHeader(KEY) String key, @RequestBody(required = false) OperationNote request) {
        if (!orderNo.matches("(?:RO-[A-F0-9-]{36}|TRC-[A-F0-9]{32})")) throw new BizException(404, "ROBOT_NOT_FOUND");
        return command("ORDER_REFUND", orderNo, key, java.util.Arrays.asList(userId, request),
                () -> purchases.refund(userId, orderNo, request == null ? null : request.operationNote(), key));
    }

    @PostMapping("/{userId}/rank/preview")
    @PreAuthorize(WRITE)
    public ApiResult<?> rankPreview(@PathVariable long userId, @RequestBody Rank request) {
        return ApiResult.ok(ranks.preview(userId, request.rank()));
    }

    @PostMapping("/{userId}/rank")
    @PreAuthorize(WRITE)
    public ApiResult<?> rank(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody Rank request) {
        return command("RANK", userId, key, request, () -> ranks.set(userId, request.rank(), true, request.operationNote(), key));
    }

    @PostMapping("/{userId}/rank/auto")
    @PreAuthorize(WRITE)
    public ApiResult<?> autoRank(@PathVariable long userId, @RequestHeader(KEY) String key,
                                @RequestBody(required = false) OperationNote request) {
        return command("RANK_AUTO", userId, key, request,
                () -> ranks.set(userId, null, false, request == null ? null : request.operationNote(), key));
    }

    @PostMapping("/{userId}/devices")
    @PreAuthorize(WRITE)
    public ApiResult<?> grant(@PathVariable long userId, @RequestHeader(KEY) String key,
                              @RequestBody RobotDeviceService.Grant request) {
        return command("DEVICES_GRANT", userId, key, request, () -> devices.grant(userId, request, key));
    }

    @PatchMapping("/devices/{deviceId}/daily-earning")
    @PreAuthorize(WRITE)
    public ApiResult<?> daily(@PathVariable long deviceId, @RequestHeader(KEY) String key,
                              @RequestBody RobotDeviceService.DailyEarning request, HttpServletResponse response) {
        return earningsCommand("DEVICE_DAILY_EARNING", deviceId, key, request, response,
                () -> devices.dailyEarning(deviceId, request, key));
    }

    @PostMapping("/{userId}/earnings/backfill")
    @PreAuthorize(WRITE)
    public ApiResult<?> backfill(@PathVariable long userId, @RequestHeader(KEY) String key,
                                 @RequestBody RobotDeviceService.Backfill request, HttpServletResponse response) {
        return earningsCommand("EARNINGS_BACKFILL", userId, key, request, response,
                () -> devices.backfill(userId, request, key));
    }

    @PostMapping
    @PreAuthorize(WRITE)
    public ApiResult<?> create(@RequestHeader(KEY) String key, @RequestBody CreateAccount request) {
        return revealOtp(command("CREATE", null, key, request, () -> robots.create(request, key)));
    }

    @PatchMapping("/{userId}/profile")
    @PreAuthorize(WRITE)
    public ApiResult<?> profile(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody ChangeProfile request) {
        return revealOtp(command("PROFILE", userId, key, request, () -> robots.changeProfile(userId, request, key)));
    }

    @PostMapping(value = "/{userId}/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public ApiResult<?> avatar(@PathVariable long userId, @RequestHeader(KEY) String key,
            @RequestPart("file") MultipartFile file, @RequestParam(required = false) String operationNote) {
        var avatar = AppUserAvatarImageService.validateRobotUpload(file);
        return command("AVATAR", userId, key, java.util.Arrays.asList(avatar.sha256(), operationNote),
                () -> robots.changeAvatar(userId, avatar, operationNote, key));
    }

    @PostMapping("/{userId}/passwords")
    @PreAuthorize(WRITE)
    public ApiResult<?> passwords(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody ChangePasswords request) {
        return command("PASSWORDS", userId, key, request, () -> robots.changePasswords(userId, request, key));
    }

    @PostMapping("/{userId}/phone/reassign")
    @PreAuthorize(WRITE)
    public ApiResult<?> phone(@PathVariable long userId, @RequestHeader(KEY) String key,
                              @RequestBody(required = false) OperationNote request) {
        ApiResult<?> result = command("PHONE_REASSIGN", userId, key, request,
                () -> robots.reassignPhone(userId, request == null ? null : request.operationNote(), key));
        if (mayRead()) return result;
        return ApiResult.ok();
    }

    @PostMapping("/{userId}/sessions/revoke")
    @PreAuthorize(WRITE)
    public ApiResult<?> revokeSessions(@PathVariable long userId, @RequestHeader(KEY) String key,
                                       @RequestBody(required = false) OperationNote request) {
        return command("SESSIONS_REVOKE", userId, key, request,
                () -> robots.revokeSessions(userId, request == null ? null : request.operationNote(), key));
    }

    @PatchMapping("/{userId}/support-agent")
    @PreAuthorize(WRITE)
    public ApiResult<?> supportAgent(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody SupportAgent request) {
        return revealOtp(command("SUPPORT_AGENT", userId, key, request,
                () -> robots.changeAdvisor(userId, request.supportAgentId(), request.operationNote(), key)));
    }

    @PatchMapping("/{userId}/sponsor")
    @PreAuthorize(WRITE)
    public ApiResult<?> sponsor(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody Sponsor request) {
        return revealOtp(command("SPONSOR", userId, key, request,
                () -> robots.changeSponsor(userId, request.sponsorUserId(), request.operationNote(), key)));
    }

    @PostMapping("/{userId}/f3-legs")
    @PreAuthorize(WRITE)
    public ApiResult<?> leg(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody Leg request) {
        return command("F3_LEG", userId, key, request,
                () -> robots.assignLeg(userId, request.memberUserId(), request.leg(), request.operationNote(), key));
    }

    @GetMapping("/{userId}/team")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> team(@PathVariable long userId) {
        return ApiResult.ok(robots.team(userId));
    }

    @GetMapping("/{userId}/team/tree")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> tree(@PathVariable long userId, @RequestParam(defaultValue = "7") int depth) {
        return ApiResult.ok(robots.teamTree(userId, depth));
    }

    @PostMapping("/status/preview")
    @PreAuthorize(WRITE)
    public ApiResult<Map<String, Object>> statusPreview(@RequestBody TeamStatus request) {
        return ApiResult.ok(robots.statusPreview(request));
    }

    @PostMapping("/status")
    @PreAuthorize(WRITE)
    public ApiResult<?> status(@RequestHeader(KEY) String key, @RequestBody TeamStatus request) {
        Long target = request.rootUserId();
        if (target == null && request.userIds() != null && request.userIds().size() == 1) {
            target = request.userIds().get(0);
        }
        return command("STATUS", target, key, request, () -> robots.changeStatus(request, key));
    }

    @PostMapping("/{userId}/balance")
    @PreAuthorize(WRITE)
    public ApiResult<?> balance(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody ChangeBalance request) {
        return command("BALANCE", userId, key, request, () -> robots.changeBalance(userId, request, key));
    }

    @GetMapping("/{userId}/bills")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> bills(@PathVariable long userId,
            @RequestParam(required = false) String asset, @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(robots.bills(userId, asset, pageNum, pageSize));
    }

    @GetMapping("/{userId}/logs")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> logs(@PathVariable long userId,
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(robots.logs(userId, pageNum, pageSize));
    }

    @GetMapping("/{userId}/payout-accounts")
    @PreAuthorize(READ)
    public ApiResult<Map<String, Object>> payoutAccounts(@PathVariable long userId) {
        return ApiResult.ok(payouts.destinations(userId));
    }

    @PutMapping("/{userId}/payout-accounts/addresses/{network}")
    @PreAuthorize(WRITE)
    public ApiResult<?> payoutAddress(@PathVariable long userId, @PathVariable String network,
                                      @RequestHeader(KEY) String key, @RequestBody Address request) {
        return privateCommand("PAYOUT_ADDRESS", userId, key, Map.of("network", network, "body", request),
                () -> payouts.prebindAddress(userId, network, request.address(), request.operationNote(), key));
    }

    @PutMapping("/{userId}/payout-accounts/bank-card")
    @PreAuthorize(WRITE)
    public ApiResult<?> payoutBankCard(@PathVariable long userId, @RequestHeader(KEY) String key, @RequestBody BankCard request) {
        return privateCommand("PAYOUT_BANK_CARD", userId, key, request,
                () -> payouts.prebindBank(userId, request.accountName(), request.accountNo(), request.operationNote(), key));
    }

    @GetMapping("/{userId}/withdrawals")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> withdrawals(@PathVariable long userId,
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(payouts.withdrawals(userId, pageNum, pageSize));
    }

    @GetMapping("/withdrawals/pending")
    @PreAuthorize(READ)
    public ApiResult<PageResult<Map<String, Object>>> pendingWithdrawals(
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResult.ok(payouts.withdrawals(null, pageNum, pageSize));
    }

    @PostMapping("/withdrawals/{withdrawalNo}/arrive")
    @PreAuthorize(WRITE)
    public ApiResult<?> arrive(@PathVariable String withdrawalNo, @RequestHeader(KEY) String key,
                                @RequestBody(required = false) OperationNote request) {
        String no = withdrawalNo(withdrawalNo);
        return privateCommand("WITHDRAWAL_ARRIVE", no, key, request,
                () -> payouts.decide(no, true, request == null ? null : request.operationNote(), key));
    }

    @PostMapping("/withdrawals/{withdrawalNo}/return")
    @PreAuthorize(WRITE)
    public ApiResult<?> returnFunds(@PathVariable String withdrawalNo, @RequestHeader(KEY) String key,
                                     @RequestBody(required = false) OperationNote request) {
        String no = withdrawalNo(withdrawalNo);
        return privateCommand("WITHDRAWAL_RETURN", no, key, request,
                () -> payouts.decide(no, false, request == null ? null : request.operationNote(), key));
    }

    private static String withdrawalNo(String input) {
        if (!input.matches("[A-Za-z0-9_-]{1,64}")) throw new BizException(404, "ROBOT_NOT_FOUND");
        return input.toUpperCase(Locale.ROOT);
    }

    private ApiResult<?> command(String operation, Object target, String key, Object content, Supplier<?> action) {
        String scope = "C7_ROBOT_" + operation + (target == null ? "" : ":" + target);
        ApiResult<?> result = idempotency.executeBound(scope, key, fingerprint(scope, content), ApiResult.class,
                "user_c7_read", target == null ? null : target.toString(), () -> {
                    try {
                        return ApiResult.ok(action.get());
                    } catch (BizException rejected) {
                        if (rejected.getCode() < 400 || rejected.getCode() >= 500) throw rejected;
                        throw new AdminCommandBusinessRejection(rejected.getCode(), rejected.getMessage(),
                                ApiResult.fail(rejected.getCode(), rejected.getMessage()));
                    }
                });
        if (result.getCode() >= 400 && result.getCode() < 500) {
            throw new BizException(result.getCode(), result.getMessage());
        }
        return result;
    }

    private ApiResult<?> earningsCommand(String operation, long target, String key, Object content,
                                          HttpServletResponse response, Supplier<ApiResult<?>> action) {
        String scope = "C7_ROBOT_" + operation + ":" + target;
        ApiResult<?> result = idempotency.executeBoundIndependent(scope, key, fingerprint(scope, content),
                ApiResult.class, "user_c7_read", Long.toString(target), action::get);
        if (result.getCode() >= 400) response.setStatus(result.getCode());
        return result;
    }

    private ApiResult<?> revealOtp(ApiResult<?> retained) {
        if (!(retained.getData() instanceof Map<?, ?> original) || retained.getCode() != 0) return retained;
        Map<Object, Object> response = new LinkedHashMap<>(original);
        if (!mayRead()) {
            response.remove("phoneFull");
            return ApiResult.ok(response);
        }
        long id = Long.parseLong(String.valueOf(original.get("userId")));
        response.put("fixedOtp", robots.fixedOtp(id));
        return ApiResult.ok(response);
    }

    private ApiResult<?> privateCommand(String operation, Object target, String key, Object content, Supplier<?> action) {
        String aad = "robot-receipt:" + fingerprint("C7_ROBOT_" + operation + ":" + target, content);
        ApiResult<?> retained = command(operation, target, key, content, () -> {
            try {
                return secrets.encrypt(json.writeValueAsString(action.get()), aad);
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("Robot payout receipt serialization failed", failure);
            }
        });
        if (retained.getCode() != 0) return retained;
        if (!mayRead()) return ApiResult.ok();
        try {
            return ApiResult.ok(json.readValue(secrets.decrypt((String) retained.getData(), aad), Object.class));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Robot payout receipt is unreadable", failure);
        }
    }

    private static boolean mayRead() {
        return SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .anyMatch(grant -> "user_c7_read".equals(grant.getAuthority()));
    }

    private String fingerprint(String scope, Object content) {
        // A plain hash of the normalized body lets a credential guess be tested offline
        // against the receipt. Use a domain-specific keyed fingerprint for C7 writes.
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            String key = credentialProperties.getEncryptionKey();
            if (key == null || key.length() < 32) throw new IllegalStateException("ROBOT_COMMAND_KEY_UNAVAILABLE");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(("nexion:c7:command:" + scope + ":" + AdminActorResolver.subjectId() + "\0")
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(json.writeValueAsBytes(content)));
        } catch (GeneralSecurityException | JsonProcessingException failure) {
            throw new IllegalStateException("Robot command fingerprint unavailable", failure);
        }
    }
}
