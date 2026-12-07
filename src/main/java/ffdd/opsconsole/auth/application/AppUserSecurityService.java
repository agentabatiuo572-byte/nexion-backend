package ffdd.opsconsole.auth.application;

import ffdd.opsconsole.shared.i18n.InterfaceLanguages;

import ffdd.opsconsole.auth.dto.AppPasswordChangeRequest;
import ffdd.opsconsole.auth.dto.AppAccountDeletionRequest;
import ffdd.opsconsole.auth.dto.AppAccountDeletionCancelRequest;
import ffdd.opsconsole.auth.dto.AppSecurityMutationResponse;
import ffdd.opsconsole.auth.dto.AppSecurityStateResponse;
import ffdd.opsconsole.auth.dto.AppTwoFactorUpdateRequest;
import ffdd.opsconsole.auth.dto.AppTwoFactorChallengeRequest;
import ffdd.opsconsole.auth.dto.AppPhoneBindingRequest;
import ffdd.opsconsole.auth.dto.UserRegistrationOtpRequest;
import ffdd.opsconsole.auth.dto.UserRegistrationOtpResponse;
import ffdd.opsconsole.auth.mapper.AppUserSecurityMapper;
import ffdd.opsconsole.auth.mapper.AppUserRegistrationMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import ffdd.opsconsole.shared.security.UserSessionRevocationService;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import ffdd.opsconsole.shared.security.infrastructure.UserSessionEntity;
import ffdd.opsconsole.shared.security.mapper.AuthSessionMapper;
import ffdd.opsconsole.user.infrastructure.UserEntity;
import ffdd.opsconsole.user.mapper.UserOpsMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AppUserSecurityService {
    private final AppPaymentPasswordService paymentPasswords;

    // Compatibility constructor for existing isolated domain tests; runtime uses the full constructor.
    public AppUserSecurityService(
            AppUserSecurityMapper securityMapper,
            AuthSessionMapper sessionMapper,
            PasswordEncoder passwordEncoder,
            AuditLogService auditLogService,
            UserOtpDeliveryService otpDeliveryService,
            AppUserSecurityVerificationGuard verificationGuard,
            UserOpsMapper userMapper,
            ffdd.opsconsole.shared.security.UserSessionRevocationService revocations,
            AppUserRegistrationService registrationService,
            AppUserRegistrationMapper registrationMapper,
            PlatformConfigFacade configFacade,
            Environment environment) {
        this(null,securityMapper,sessionMapper,passwordEncoder,auditLogService,otpDeliveryService,verificationGuard,userMapper,revocations,registrationService,registrationMapper,configFacade,environment);
    }
    private static final int SESSION_IDLE_DAYS = 30;
    private static final int MAX_PASSWORD_LENGTH = 64;
    private static final String SESSION_ID_PATTERN = "[A-Za-z0-9_-]{1,128}";
    private static final Set<String> WEAK_PASSWORDS = Set.of(
            "12345678", "123456789", "password", "password1", "passw0rd",
            "qwerty123", "admin123", "welcome1", "letmein1");
    private static final int TWO_FACTOR_OTP_TTL_MINUTES = 10;

    private final AppUserSecurityMapper securityMapper;
    private final AuthSessionMapper sessionMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogService auditLogService;
    private final UserOtpDeliveryService otpDeliveryService;
    private final AppUserSecurityVerificationGuard verificationGuard;
    private final UserOpsMapper userMapper;
    private final ffdd.opsconsole.shared.security.UserSessionRevocationService revocations;
    private final AppUserRegistrationService registrationService;
    private final AppUserRegistrationMapper registrationMapper;
    private final PlatformConfigFacade configFacade;
    private final Environment environment;

    public ffdd.opsconsole.shared.api.ApiResult<UserRegistrationOtpResponse> sendPhoneBindingChallenge(
            Long userId, UserRegistrationOtpRequest request, String clientAddress) {
        if (UserAuthEnvironment.resolve(environment).orElse(null) != UserAuthEnvironment.PRODUCTION)
            throw new BizException(503, "USER_PHONE_BINDING_UNAVAILABLE");
        UserEntity user = requireProviderAccountWithoutPhone(userId, false);
        if (request == null || !SupportedUserPhonePolicy.isSupportedDestination(request.countryCode(), request.phone()))
            throw new BizException(422, "USER_PHONE_INVALID");
        if (phoneTaken(request.countryCode(), request.phone())) throw new BizException(409, "USER_PHONE_ALREADY_USED");
        return registrationService.sendOtp(new UserRegistrationOtpRequest(request.countryCode(), request.phone(),
                request.captchaTicket(), InterfaceLanguages.baseCode(user.getLanguage())), clientAddress);
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public ffdd.opsconsole.shared.api.ApiResult<Map<String, Object>> bindPhone(Long userId, AppPhoneBindingRequest request) {
        if (request == null || !SupportedUserPhonePolicy.isSupportedDestination(request.countryCode(), request.phone())
                || request.challengeNo() == null || !request.challengeNo().matches("REG-[a-f0-9]{32}")
                || request.code() == null || !request.code().matches("[0-9]{6}"))
            throw new BizException(422, "USER_PHONE_BINDING_INVALID");
        requireProviderAccountWithoutPhone(userId, true);
        String countryCode = request.countryCode().trim().replace(" ", "");
        if (!countryCode.startsWith("+")) countryCode = "+" + countryCode;
        String phone = request.phone().trim();
        if (phoneTaken(countryCode, phone)) throw new BizException(409, "USER_PHONE_ALREADY_USED");
        UserAuthEnvironment audience = UserAuthEnvironment.resolve(environment).orElse(null);
        if (audience != UserAuthEnvironment.PRODUCTION) throw new BizException(503, "USER_PHONE_BINDING_UNAVAILABLE");
        AppOtpPolicy policy = AppOtpPolicy.load(configFacade);
        if (registrationMapper.consumeValidChallengeInEnvironment(request.challengeNo(), countryCode, phone,
                audience.name(), request.code(), policy.maxVerifyAttempts()) != 1) {
            registrationMapper.recordInvalidAttemptInEnvironment(request.challengeNo(), countryCode, phone,
                    audience.name(), policy.maxVerifyAttempts());
            throw new PreWriteRejection(422, "USER_PHONE_BINDING_CODE_INVALID");
        }
        yieldRobotPhoneToVerifiedOwner(countryCode, phone);
        try {
            if (registrationMapper.bindPhone(userId, countryCode, phone) != 1)
                throw new BizException(409, "USER_PHONE_ALREADY_BOUND");
        } catch (DuplicateKeyException conflict) {
            throw new BizException(409, "USER_PHONE_ALREADY_USED");
        }
        recordRequired(userId, "USER_PHONE_BOUND", "USER_SECURITY", String.valueOf(userId),
                Map.of("countryCode", countryCode, "phoneMasked", maskPhone(phone)));
        if (paymentPasswords!=null) paymentPasswords.recordVerifiedPhone(userId,countryCode,phone);
        return ffdd.opsconsole.shared.api.ApiResult.ok(Map.of("status", "PHONE_BOUND"));
    }

    void yieldRobotPhoneToVerifiedOwner(String countryCode, String phone) {
        if (registrationService != null) registrationService.yieldRobotPhoneToVerifiedOwner(countryCode, phone);
    }

    private UserEntity requireProviderAccountWithoutPhone(Long userId, boolean lock) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        UserEntity user = lock ? userMapper.findLoginUserForUpdate(userId) : userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(0).equals(user.getSandbox()))
            throw new BizException(403, "USER_PHONE_BINDING_UNAVAILABLE");
        if (StringUtils.hasText(user.getPhone())) throw new BizException(409, "USER_PHONE_ALREADY_BOUND");
        if (userMapper.countProviderIdentities(userId) < 1) throw new BizException(403, "USER_PHONE_BINDING_UNAVAILABLE");
        return user;
    }

    private boolean phoneTaken(String countryCode, String phone) {
        String country = countryCode.trim().replace("+", "");
        phone = phone.trim();
        String alternative = country.equals("84")
                ? (phone.startsWith("0") ? phone.substring(1) : "0" + phone) : phone;
        return registrationMapper.countPhoneOwners("+" + country, country, phone.trim(), alternative) > 0;
    }

    @Transactional(readOnly = true)
    public AppSecurityStateResponse overview(Long userId, String currentSessionId) {
        return overview(userId, currentSessionId, null);
    }

    @Transactional(readOnly = true)
    public AppSecurityStateResponse overview(Long userId, String currentSessionId, String cursor) {
        requireContext(userId, currentSessionId);
        Long beforeId = null;
        if (cursor != null) {
            try {
                if (!cursor.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
                beforeId = Long.valueOf(cursor);
            } catch (NumberFormatException ex) { throw new BizException(422, "SECURITY_CURSOR_INVALID"); }
        }
        int idleDays = effectiveSessionIdleDays();
        UserSessionEntity current = sessionMapper.currentUserSession(userId, currentSessionId, idleDays);
        String currentKey = UserSessionRevocationService.sessionGroupKey(current);
        var rows = sessionMapper.pageSessionGroups(userId, idleDays, beforeId, beforeId == null,
                currentKey, 21);
        List<AppSecurityStateResponse.Session> sessions = rows.stream().limit(20)
                .map(row -> toResponse(row, currentKey != null
                        && currentKey.equals(UserSessionRevocationService.sessionGroupKey(row))))
                .toList();
        String nextCursor = rows.size() > 20 ? String.valueOf(rows.get(19).getId()) : null;
        return new AppSecurityStateResponse(
                securityMapper.twoFactorEnabled(userId),
                securityMapper.passwordChangedAt(userId),
                sessions, nextCursor);
    }

    private int effectiveSessionIdleDays() {
        try {
            String configured = securityMapper.sessionIdleDaysConfig();
            int value = Integer.parseInt(configured == null ? null : configured.trim());
            return value >= 7 && value <= 90 ? value : SESSION_IDLE_DAYS;
        } catch (NumberFormatException ex) {
            return SESSION_IDLE_DAYS;
        }
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public AppSecurityMutationResponse changePassword(
            Long userId, String currentSessionId, String commandKey, AppPasswordChangeRequest request) {
        requireContext(userId, currentSessionId);
        if (commandKey == null || !commandKey.matches("[A-Za-z0-9:_-]{8,128}"))
            throw new BizException(422, "PASSWORD_COMMAND_KEY_INVALID");
        // Use the same guard -> account order as OAuth binding and other password checks.
        verificationGuard.lock(userId);
        // The user row serializes simultaneous attempts; the receipt commits atomically with the change.
        String hash = securityMapper.passwordHashForUpdate(userId);
        if (!StringUtils.hasText(hash)) throw new BizException(401, "USER_AUTH_REQUIRED");
        var receipt = securityMapper.passwordChangeReceipt(userId, currentSessionId, commandKey);
        if (receipt != null) {
            if (request == null || !safeMatches(request.newPassword(), hash))
                throw new BizException(409, "PASSWORD_COMMAND_INPUT_CHANGED");
            return receipt;
        }
        var result = changePassword(userId, currentSessionId, request);
        if (securityMapper.insertPasswordChangeReceipt(userId, currentSessionId, commandKey,
                result.passwordChangedAt(), result.revokedSessionCount()) != 1)
            throw new IllegalStateException("PASSWORD_COMMAND_RECEIPT_FAILED");
        return result;
    }

    public AppSecurityMutationResponse passwordCommandReceipt(Long userId, String sessionId, String commandKey) {
        requireContext(userId, sessionId);
        if (commandKey == null || !commandKey.matches("[A-Za-z0-9:_-]{8,128}"))
            throw new BizException(422, "PASSWORD_COMMAND_KEY_INVALID");
        return securityMapper.passwordChangeReceipt(userId, sessionId, commandKey);
    }

    @Transactional
    public AppSecurityMutationResponse revokeSession(Long userId, String currentSessionId, String targetSessionId) {
        requireContext(userId, currentSessionId);
        if (!StringUtils.hasText(targetSessionId)) {
            throw new BizException(422, "SESSION_ID_REQUIRED");
        }
        String normalizedTarget = targetSessionId.trim();
        if (!normalizedTarget.matches(SESSION_ID_PATTERN)) {
            throw new BizException(422, "SESSION_ID_INVALID");
        }
        UserSessionEntity target = sessionMapper.findOwnedSession(normalizedTarget, userId);
        if (target == null) throw new BizException(404, "SESSION_NOT_ACTIVE_OR_NOT_OWNED");
        UserSessionEntity current = sessionMapper.findOwnedSession(currentSessionId, userId);
        String currentGroup = UserSessionRevocationService.sessionGroupKey(current);
        String targetGroup = UserSessionRevocationService.sessionGroupKey(target);
        if ((currentGroup != null && currentGroup.equals(targetGroup))
                || currentSessionId.equals(normalizedTarget)
                || sessionMapper.countSameUserSessionChain(userId, currentSessionId, normalizedTarget) > 0) {
            throw new BizException(409, "CURRENT_SESSION_REVOKE_FORBIDDEN");
        }
        int revoked = revocations.revokeGroup(userId, normalizedTarget);
        if (revoked <= 0) {
            throw new BizException(404, "SESSION_NOT_ACTIVE_OR_NOT_OWNED");
        }
        recordRequired(userId, "USER_SESSION_REVOKED", "USER_SESSION", shortId(normalizedTarget),
                Map.of("scope", "ONE_OTHER_SESSION", "revokedSessionCount", revoked));
        return AppSecurityMutationResponse.sessions(revoked);
    }

    @Transactional
    public AppSecurityMutationResponse revokeOtherSessions(Long userId, String currentSessionId) {
        requireContext(userId, currentSessionId);
        int revoked = revocations.revokeOthersInGroup(userId, currentSessionId);
        recordRequired(userId, "USER_OTHER_SESSIONS_REVOKED", "USER_SESSION", String.valueOf(userId),
                Map.of("scope", "ALL_OTHER_SESSIONS", "revokedSessionCount", revoked));
        return AppSecurityMutationResponse.sessions(revoked);
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public AppSecurityMutationResponse changePassword(
            Long userId, String currentSessionId, AppPasswordChangeRequest request) {
        requireContext(userId, currentSessionId);
        if (request == null || !strongPassword(request.newPassword())) {
            throw new BizException(422, "USER_NEW_PASSWORD_POLICY_REJECTED");
        }
        String passwordHash = verifyCurrentPassword(userId, request.currentPassword(), "PASSWORD_CHANGE");
        if (safeMatches(request.newPassword(), passwordHash)) {
            throw new PreWriteRejection(422, "USER_NEW_PASSWORD_MUST_DIFFER");
        }
        if (securityMapper.updatePasswordHash(userId, passwordEncoder.encode(request.newPassword())) != 1
                || securityMapper.markPasswordChanged(userId) < 1) {
            throw new IllegalStateException("USER_PASSWORD_STATE_CHANGED");
        }
        int revoked = revocations.revokeOthers(userId, currentSessionId);
        LocalDateTime changedAt = securityMapper.passwordChangedAt(userId);
        recordRequired(userId, "USER_PASSWORD_CHANGED", "USER_SECURITY", String.valueOf(userId),
                Map.of("revokedOtherSessionCount", revoked));
        return AppSecurityMutationResponse.password(changedAt == null ? LocalDateTime.now() : changedAt, revoked);
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public Map<String, Object> sendTwoFactorChallenge(Long userId, AppTwoFactorChallengeRequest request) {
        if (userId == null || userId <= 0) throw new BizException(401, "USER_AUTH_REQUIRED");
        if (request == null || request.enabled() == null || !StringUtils.hasText(request.currentPassword())) {
            throw new BizException(422, "CURRENT_PASSWORD_REQUIRED");
        }
        verifyCurrentPassword(userId, request.currentPassword(), "TWO_FACTOR_CHALLENGE");
        UserEntity user = userMapper.selectById(userId);
        if (user == null || !SupportedUserPhonePolicy.isSupportedDestination(
                user.getCountryCode(), user.getPhone())) {
            throw new PreWriteRejection(422, "USER_PHONE_INVALID");
        }
        int cooldownSeconds = AppOtpPolicy.sendCooldownSeconds(configFacade);
        Integer retryAfterSeconds = userMapper.securityOtpRetryAfterSeconds(userId, cooldownSeconds);
        if (retryAfterSeconds != null) {
            throw new TwoFactorChallengeCooldown(retryAfterSeconds);
        }
        if (!otpDeliveryService.available(user.getCountryCode())) {
            throw new PreWriteRejection(503, "USER_OTP_DELIVERY_UNAVAILABLE");
        }
        String direction = request.enabled() ? "E" : "D";
        String challengeNo = "SEC2FA-" + direction + "-" + UUID.randomUUID().toString().replace("-", "");
        String code;
        try {
            code = otpDeliveryService.verificationCode(user.getCountryCode());
        } catch (RuntimeException ex) {
            throw new PreWriteRejection(503, "USER_OTP_DELIVERY_UNAVAILABLE");
        }
        userMapper.invalidateOpenSecurityOtpChallenges(userId);
        if (userMapper.createLoginOtpChallenge(userId, challengeNo, code, TWO_FACTOR_OTP_TTL_MINUTES) != 1) {
            throw new IllegalStateException("USER_TWO_FACTOR_CHALLENGE_NOT_CREATED");
        }
        try {
            otpDeliveryService.deliver(user.getCountryCode(), user.getPhone(), challengeNo, code,
                    TWO_FACTOR_OTP_TTL_MINUTES, InterfaceLanguages.baseCode(user.getLanguage()));
        } catch (RuntimeException ex) {
            throw new BizException(503, "USER_OTP_DELIVERY_UNAVAILABLE");
        }
        // Start the resend window after delivery accepts the challenge.
        userMapper.markSecurityOtpChallengeSent(userId, challengeNo, TWO_FACTOR_OTP_TTL_MINUTES);
        recordRequired(userId, "USER_TWO_FACTOR_CHALLENGE_SENT", "USER_SECURITY", String.valueOf(userId),
                Map.of("targetEnabled", request.enabled(), "challengeNo", shortId(challengeNo)));
        return Map.of("challengeNo", challengeNo, "expiresInSeconds", TWO_FACTOR_OTP_TTL_MINUTES * 60,
                "phoneMasked", maskPhone(user.getPhone()), "resendAfterSeconds", cooldownSeconds);
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public AppSecurityMutationResponse updateTwoFactor(Long userId, AppTwoFactorUpdateRequest request) {
        if (userId == null || userId <= 0) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
        if (request == null || request.enabled() == null || !StringUtils.hasText(request.currentPassword())) {
            throw new BizException(422, "CURRENT_PASSWORD_REQUIRED");
        }
        verifyCurrentPassword(userId, request.currentPassword(), "TWO_FACTOR_UPDATE");
        boolean enabled = request.enabled();
        String expectedPrefix = enabled ? "SEC2FA-E-" : "SEC2FA-D-";
        if (!StringUtils.hasText(request.challengeNo()) || !request.challengeNo().startsWith(expectedPrefix)
                || !StringUtils.hasText(request.code()) || !request.code().trim().matches("\\d{6}")) {
            throw new BizException(422, "USER_TWO_FACTOR_OTP_REQUIRED");
        }
        if (userMapper.consumeValidSecurityOtp(userId, request.challengeNo().trim(), request.code().trim()) != 1) {
            throw new PreWriteRejection(401, "USER_TWO_FACTOR_OTP_INVALID_OR_EXPIRED");
        }
        if (securityMapper.twoFactorEnabled(userId) == enabled) {
            return AppSecurityMutationResponse.twoFactor(enabled);
        }
        if (securityMapper.upsertTwoFactor(userId, enabled) < 1) {
            throw new IllegalStateException("USER_TWO_FACTOR_STATE_CHANGED");
        }
        recordRequired(userId, enabled ? "USER_TWO_FACTOR_ENABLED" : "USER_TWO_FACTOR_DISABLED",
                "USER_SECURITY", String.valueOf(userId), Map.of("twoFactorEnabled", enabled));
        return AppSecurityMutationResponse.twoFactor(enabled);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> accountDeletionStatus(Long userId, String currentSessionId) {
        requireContext(userId, currentSessionId);
        Map<String, Object> row = securityMapper.latestAccountDeletionRequest(userId);
        return row == null ? Map.of("status", "NONE") : immutableMap(row);
    }

    @Transactional(noRollbackFor = PreWriteRejection.class)
    public Map<String, Object> requestAccountDeletion(
            Long userId,
            String currentSessionId,
            String idempotencyKey,
            AppAccountDeletionRequest request) {
        requireContext(userId, currentSessionId);
        if (!StringUtils.hasText(idempotencyKey) || idempotencyKey.trim().length() > 160) {
            throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        }
        if (request == null || !"DELETE".equals(request.confirmation())) {
            throw new BizException(422, "ACCOUNT_DELETION_CONFIRMATION_REQUIRED");
        }
        String originalReason = StringUtils.hasText(request.reason()) ? request.reason().trim() : null;
        if (originalReason != null && originalReason.length() > 255) {
            throw new BizException(422, "ACCOUNT_DELETION_REASON_INVALID");
        }
        verifyCurrentPassword(userId, request.currentPassword(), "ACCOUNT_DELETION_REQUEST");
        Map<String, Object> retained = securityMapper.accountDeletionRequestForUpdate(userId, idempotencyKey.trim());
        if (retained != null) {
            return immutableMap(retained);
        }
        Map<String, Object> existing = securityMapper.latestAccountDeletionRequest(userId);
        if (existing != null && Set.of("REQUESTED", "IN_REVIEW", "BLOCKED", "COMPLETED").contains(
                String.valueOf(existing.get("status")))) {
            return immutableMap(existing);
        }
        String requestNo = "ADR-" + UUID.randomUUID().toString().replace("-", "");
        int inserted = securityMapper.insertAccountDeletionRequest(
                requestNo, userId, idempotencyKey.trim(), originalReason);
        Map<String, Object> authoritative = securityMapper.accountDeletionRequestForUpdate(
                userId, idempotencyKey.trim());
        if (authoritative == null && inserted == 0) {
            authoritative = securityMapper.latestAccountDeletionRequest(userId);
        }
        if (authoritative == null) {
            throw new IllegalStateException("ACCOUNT_DELETION_REQUEST_RESULT_UNKNOWN");
        }
        if (inserted == 1) {
            recordRequired(userId, "USER_ACCOUNT_DELETION_REQUESTED", "USER_ACCOUNT_DELETION",
                    String.valueOf(authoritative.get("requestNo")),
                    Map.of("status", "REQUESTED", "currentSessionRevoked", false));
        }
        return immutableMap(authoritative);
    }

    @Transactional
    public Map<String, Object> cancelAccountDeletion(
            Long userId, String currentSessionId, String idempotencyKey, AppAccountDeletionCancelRequest request) {
        requireContext(userId, currentSessionId);
        if (!StringUtils.hasText(idempotencyKey) || idempotencyKey.trim().length() > 160) {
            throw new BizException(422, "IDEMPOTENCY_KEY_INVALID");
        }
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 0) {
            throw new BizException(422, "ACCOUNT_DELETION_VERSION_REQUIRED");
        }
        String reason = StringUtils.hasText(request.reason()) ? request.reason().trim() : "USER_REQUESTED_CANCEL";
        if (reason.length() > 255) throw new BizException(422, "ACCOUNT_DELETION_REASON_INVALID");
        Map<String, Object> current = securityMapper.latestAccountDeletionRequest(userId);
        if (current == null) throw new BizException(404, "ACCOUNT_DELETION_REQUEST_NOT_FOUND");
        String status = String.valueOf(current.get("status"));
        if ("CANCELLED".equals(status)) return immutableMap(current);
        AccountDeletionStateMachine.requireTransition(status, "CANCELLED", reason);
        long version = ((Number) current.get("version")).longValue();
        if (version != request.expectedVersion()) throw new BizException(409, "ACCOUNT_DELETION_VERSION_CONFLICT");
        String requestNo = String.valueOf(current.get("requestNo"));
        if (securityMapper.transitionAccountDeletion(requestNo, status, "CANCELLED", version, reason, null) != 1) {
            throw new BizException(409, "ACCOUNT_DELETION_CONCURRENT_UPDATE");
        }
        Map<String, Object> updated = securityMapper.accountDeletionByRequestNo(requestNo);
        recordRequired(userId, "USER_ACCOUNT_DELETION_CANCELLED", "USER_ACCOUNT_DELETION", requestNo,
                Map.of("status", "CANCELLED", "reason", reason));
        return immutableMap(updated);
    }

    private Map<String, Object> immutableMap(Map<String, Object> value) {
        Map<String, Object> copy = new LinkedHashMap<>(value);
        copy.putIfAbsent("originalReason", null);
        return Collections.unmodifiableMap(copy);
    }

    private AppSecurityStateResponse.Session toResponse(UserSessionEntity row, boolean current) {
        LocalDateTime lastActiveAt = row.getLastActiveAt() == null ? row.getCreatedAt() : row.getLastActiveAt();
        if (row.getCreatedAt() != null && (lastActiveAt == null || lastActiveAt.isBefore(row.getCreatedAt()))) {
            // A session cannot be active before it was created. Older hosts wrote
            // last_active_at with the JVM's local zone while created_at used the
            // business zone, making a fresh login appear an hour old.
            lastActiveAt = row.getCreatedAt();
        }
        return new AppSecurityStateResponse.Session(
                row.getRefreshTokenId(),
                StringUtils.hasText(row.getDeviceName()) ? row.getDeviceName().trim() : "UVEL App / H5",
                maskIp(row.getClientIp()),
                lastActiveAt,
                current);
    }

    private String maskIp(String value) {
        if (!StringUtils.hasText(value)) return "";
        String ip = value.trim();
        int lastDot = ip.lastIndexOf('.');
        if (lastDot > 0) return ip.substring(0, lastDot) + ".*";
        String[] parts = ip.split(":");
        if (parts.length > 2) return String.join(":", java.util.Arrays.copyOf(parts, Math.min(4, parts.length))) + ":*";
        return "";
    }

    private String maskPhone(String value) {
        if (!StringUtils.hasText(value)) return "";
        String phone = value.trim();
        if (phone.length() <= 4) return "****";
        return "****" + phone.substring(phone.length() - 4);
    }

    private void requireContext(Long userId, String currentSessionId) {
        if (userId == null || userId <= 0 || !StringUtils.hasText(currentSessionId)) {
            throw new BizException(401, "USER_AUTH_REQUIRED");
        }
    }

    private boolean safeMatches(String rawPassword, String encodedPassword) {
        try {
            return passwordEncoder.matches(rawPassword, encodedPassword);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean strongPassword(String password) {
        if (!StringUtils.hasText(password) || password.length() < 8 || password.length() > MAX_PASSWORD_LENGTH) return false;
        if (!password.matches(".*[A-Za-z].*") || !password.matches(".*\\d.*")) return false;
        if (password.matches(".*(.)\\1{5,}.*")) return false;
        return !WEAK_PASSWORDS.contains(password.toLowerCase(Locale.ROOT));
    }

    private boolean validRawPassword(String password) {
        return StringUtils.hasText(password) && password.length() <= MAX_PASSWORD_LENGTH;
    }

    String verifyCurrentPassword(Long userId, String rawPassword, String operation) {
        if (!verificationGuard.allowed(userId, operation)) {
            throw new PreWriteRejection(429, "USER_SECURITY_VERIFICATION_RATE_LIMITED");
        }
        if (!validRawPassword(rawPassword)) {
            rejectCurrentPassword(userId, operation);
        }
        String passwordHash = securityMapper.passwordHashForUpdate(userId);
        if (!StringUtils.hasText(passwordHash) || !safeMatches(rawPassword, passwordHash)) {
            rejectCurrentPassword(userId, operation);
        }
        verificationGuard.clear(userId);
        return passwordHash;
    }

    private void rejectCurrentPassword(Long userId, String operation) {
        AppUserSecurityVerificationGuard.VerificationFailure failure =
                verificationGuard.recordFailure(userId, operation);
        if (failure.rateLimited()) {
            throw new PreWriteRejection(429, "USER_SECURITY_VERIFICATION_RATE_LIMITED");
        }
        throw new PreWriteRejection(401, "CURRENT_PASSWORD_INVALID");
    }

    private String shortId(String id) {
        return id.length() <= 12 ? id : id.substring(0, 6) + "..." + id.substring(id.length() - 4);
    }

    private void recordRequired(Long userId, String action, String resourceType, String resourceId, Object detail) {
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action(action)
                .resourceType(resourceType)
                .resourceId(resourceId)
                .userId(userId)
                .actorId(userId)
                .actorType("USER")
                .actorUsername("user:" + userId)
                .result("SUCCESS")
                .riskLevel("HIGH")
                .detail(detail)
                .build());
    }

    /**
     * A rejection raised before a security mutation writes business state. Committing only this
     * subtype preserves the verification counter/audit (or a successful guard clear) while an
     * audit/outbox failure after a real mutation still rolls the whole transaction back.
     */
    static class PreWriteRejection extends BizException {
        PreWriteRejection(int code, String message) {
            super(code, message);
        }
    }

    public static final class TwoFactorChallengeCooldown extends PreWriteRejection {
        private final int retryAfterSeconds;

        TwoFactorChallengeCooldown(int retryAfterSeconds) {
            super(429, "USER_OTP_SEND_RATE_LIMITED");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public int retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
