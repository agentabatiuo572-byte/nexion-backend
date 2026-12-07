package ffdd.opsconsole.content.application;

import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.AppRiskDisclosureView;
import ffdd.opsconsole.content.domain.DisclosureDraftView;
import ffdd.opsconsole.content.domain.DisclosureGateActionView;
import ffdd.opsconsole.content.domain.DisclosureJurisdictionView;
import ffdd.opsconsole.content.domain.TrustDisclosureRepository;
import ffdd.opsconsole.content.dto.AppRiskDisclosureAckRequest;
import ffdd.opsconsole.content.facade.RiskDisclosureGateFacade;
import ffdd.opsconsole.content.infrastructure.DisclosureAckStatusEntity;
import ffdd.opsconsole.content.mapper.DisclosureAckStatusMapper;
import ffdd.opsconsole.content.mapper.DisclosureAckStatusMapper.UserAttribution;
import ffdd.opsconsole.emergency.web.GeoBlockEnforcementFilter;
import ffdd.opsconsole.risk.facade.TamperDetectionPublisher;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.outbox.EventOutboxService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@ApplicationService
@RequiredArgsConstructor
public class AppRiskDisclosureService implements RiskDisclosureGateFacade {
    private static final int READ_TOKEN_BYTES = 32;
    private static final int MAX_BUSINESS_FLOW_ID_LENGTH = 128;

    private final TrustDisclosureRepository repository;
    private final DisclosureAckStatusMapper ackMapper;
    private final Clock clock;
    private final RiskDisclosureAckProperties ackProperties;
    private final AuditLogService auditLogService;
    private final TamperDetectionPublisher tamperDetectionPublisher;
    private final EventOutboxService eventOutboxService;
    private final Environment environment;
    private final SecureRandom secureRandom = new SecureRandom();

    @Transactional
    public ApiResult<AppRiskDisclosureView> current(Long userId) {
        return current(userId, null);
    }

    @Transactional
    public ApiResult<AppRiskDisclosureView> current(Long userId, String locale) {
        return currentAndPublish(userId, locale);
    }

    @Transactional(readOnly = true)
    public ApiResult<AppRiskDisclosureView> publicCurrent(String country) {
        return publicCurrent(country, null);
    }

    @Transactional(readOnly = true)
    public ApiResult<AppRiskDisclosureView> publicCurrent(String country, String locale) {
        // Caller-selected country is only for reading public text.
        if (!StringUtils.hasText(CountryCodeNormalizer.normalize(country))) {
            return ApiResult.fail(422, "RISK_DISCLOSURE_COUNTRY_REQUIRED");
        }
        return loadCurrent(null, country, false, locale);
    }

    @Transactional(readOnly = true)
    public ApiResult<AppRiskDisclosureView> publishedForRobot(String locale) {
        return loadCurrent(null, "+84", false, locale, true);
    }

    @Transactional
    public ApiResult<AppRiskDisclosureView> acknowledge(Long userId, AppRiskDisclosureAckRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            return ApiResult.fail(422, "RISK_DISCLOSURE_CONFIRMATION_REQUIRED");
        }
        if (!StringUtils.hasText(request.acknowledgmentToken())) {
            return ApiResult.fail(422, "RISK_DISCLOSURE_READ_TOKEN_REQUIRED");
        }
        ApiResult<AppRiskDisclosureView> current = loadCurrent(userId, null, false, null);
        if (current.getCode() != 0) return current;
        AppRiskDisclosureView disclosure = current.getData();
        if (!StringUtils.hasText(request.jurisdiction()) || !StringUtils.hasText(request.version())
                || !disclosure.jurisdiction().equalsIgnoreCase(request.jurisdiction().trim())
                || !disclosure.version().equals(request.version().trim())) {
            tamperDetectionPublisher.publish(userId, "risk_disclosure_ack",
                    "客户端提交的风险披露法域或版本与服务器当前状态不一致，服务器未修改确认状态",
                    "/api/legal/risk-disclosure/acknowledgment");
            return ApiResult.fail(409, "RISK_DISCLOSURE_VERSION_CHANGED");
        }
        String tokenHash = hashToken(request.acknowledgmentToken().trim());
        LocalDateTime consumedAt = now();
        if (ackMapper.consumeReadToken(tokenHash, userId, disclosure.jurisdiction(), disclosure.version(),
                consumedAt, consumedAt.minusSeconds(ackProperties.boundedMinReadSeconds())) != 1) {
            tamperDetectionPublisher.publish(userId, "risk_disclosure_ack",
                    "客户端提交的风险披露阅读凭证无效或已使用，服务器未修改确认状态",
                    "/api/legal/risk-disclosure/acknowledgment");
            return ApiResult.fail(409, "RISK_DISCLOSURE_READ_TOKEN_INVALID");
        }
        ackMapper.acknowledge(userId, disclosure.jurisdiction(), disclosure.version(), now());
        auditAcknowledgment(userId, disclosure);
        publishUserEvent(
                userId,
                "DISCLOSURE_ACK", userId + ":" + disclosure.jurisdiction(), "disclosure.acked",
                Map.of(
                        "jurisdiction", disclosure.jurisdiction(),
                        "version", disclosure.version(),
                        "dual_gate_satisfied", true));
        return loadCurrent(userId, null, false, null);
    }

    @Transactional
    public ApiResult<Void> checkGate(Long userId, String actionKey) {
        return checkUserGate(userId, actionKey, null);
    }

    @Transactional
    public ApiResult<Void> checkGate(Long userId, String actionKey, String businessFlowId) {
        return checkUserGate(userId, actionKey, businessFlowId);
    }

    @Override
    @Transactional
    public ApiResult<Void> checkUserGate(Long userId, String actionKey, String businessFlowId) {
        return evaluateUserGate(userId, actionKey, businessFlowId, true);
    }

    @Override
    public ApiResult<Void> previewUserGate(Long userId, String actionKey) {
        return evaluateUserGate(userId, actionKey, null, false);
    }

    private ApiResult<Void> evaluateUserGate(Long userId, String actionKey, String businessFlowId,
                                             boolean recordBlocked) {
        if (!StringUtils.hasText(actionKey)) return ApiResult.fail(422, "DISCLOSURE_GATE_ACTION_REQUIRED");
        if (StringUtils.hasText(businessFlowId) && businessFlowId.trim().length() > MAX_BUSINESS_FLOW_ID_LENGTH) {
            return ApiResult.fail(422, "DISCLOSURE_GATE_BUSINESS_FLOW_ID_INVALID");
        }
        DisclosureGateActionView action = repository.listGateActions().stream()
                .filter(row -> row.key().equalsIgnoreCase(actionKey.trim()))
                .findFirst().orElse(null);
        if (action == null) return ApiResult.fail(404, "DISCLOSURE_GATE_ACTION_NOT_FOUND");
        if (!action.active()) return ApiResult.ok(null);
        ApiResult<AppRiskDisclosureView> current = loadCurrent(userId, null, false, null);
        if (current.getCode() != 0) return ApiResult.fail(current.getCode(), current.getMessage());
        if (!current.getData().acknowledged()) {
            if (recordBlocked) recordBlockedOnce(userId, current.getData().jurisdiction(),
                    current.getData().version(), action.key(), businessFlowId);
            return ApiResult.fail(409, "RISK_DISCLOSURE_ACK_REQUIRED");
        }
        return ApiResult.ok(null);
    }

    private ApiResult<AppRiskDisclosureView> loadCurrent(Long userId, String publicCountry, boolean issueReadToken, String locale) {
        return loadCurrent(userId, publicCountry, issueReadToken, locale, false);
    }

    private ApiResult<AppRiskDisclosureView> loadCurrent(Long userId, String publicCountry, boolean issueReadToken,
            String locale, boolean robot) {
        if ((userId == null && !StringUtils.hasText(publicCountry)) || (userId != null && userId <= 0)) {
            return ApiResult.fail(401, "USER_AUTH_REQUIRED");
        }
        JurisdictionResolution resolution = resolveJurisdiction(userId, publicCountry, robot);
        if (resolution.error() != null) return ApiResult.fail(resolution.error().code(), resolution.error().message());
        DisclosureJurisdictionView jurisdiction = resolution.jurisdiction();
        DisclosureDraftView disclosure = repository.findDisclosureVersion(jurisdiction.code(), jurisdiction.version()).orElse(null);
        if (disclosure == null || !("published".equalsIgnoreCase(disclosure.status())
                || "superseded".equalsIgnoreCase(disclosure.status()))) {
            return ApiResult.fail(404, "RISK_DISCLOSURE_PUBLISHED_VERSION_NOT_FOUND");
        }
        DisclosureAckStatusEntity ack = userId == null ? null : ackMapper.findUserAck(userId, jurisdiction.code());
        boolean acknowledged = ack != null && "ACKED".equalsIgnoreCase(ack.getAckStatus())
                && disclosure.version().equals(ack.getAcknowledgedVersion())
                && disclosure.version().equals(ack.getRequiredVersion());
        IssuedReadToken token = userId != null && !acknowledged && issueReadToken
                ? issueReadToken(userId, jurisdiction.code(), disclosure.version()) : null;
        boolean localSandbox = isStrictLocalSandbox();
        String code = InterfaceLanguages.baseCode(locale);
        String summary = switch (code) {
            case "zh" -> disclosure.zh();
            case "vi" -> disclosure.vi();
            default -> disclosure.translations().getOrDefault(code, disclosure.en());
        };
        return ApiResult.ok(new AppRiskDisclosureView(
                localSandbox ? "mock" : "server",
                localSandbox ? "SANDBOX" : "PRODUCTION",
                jurisdiction.code(), jurisdiction.name(), disclosure.version(), disclosure.languageScope(),
                disclosure.effectiveDate(), acknowledged, acknowledged ? ack.getAcknowledgedAt() : null,
                repository.listChapters(jurisdiction.code(), disclosure.version()).stream().map(chapter -> chapter.forLanguage(code)).toList(),
                token == null ? null : token.rawToken(),
                token == null ? null : token.expiresAt().atZone(clock.getZone()).toOffsetDateTime(),
                ackProperties.boundedMinReadSeconds(), summary));
    }

    private ApiResult<AppRiskDisclosureView> currentAndPublish(Long userId, String locale) {
        ApiResult<AppRiskDisclosureView> current = loadCurrent(userId, null, true, locale);
        if (current.getCode() == 0) {
            AppRiskDisclosureView disclosure = current.getData();
            publishUserEvent(
                    userId,
                    "DISCLOSURE_VIEW", userId + ":" + disclosure.jurisdiction(), "disclosure.viewed",
                    Map.of(
                            "jurisdiction", disclosure.jurisdiction(),
                            "version", disclosure.version(),
                            "gated_action_context", "direct"));
        }
        return current;
    }

    private JurisdictionResolution resolveJurisdiction(Long userId, String publicCountry, boolean robot) {
        if (isStrictLocalSandbox()) {
            if (robot || !Integer.valueOf(1).equals(ackMapper.isSandboxUser(userId))) {
                return JurisdictionResolution.error(403, "RISK_DISCLOSURE_SANDBOX_USER_REQUIRED");
            }
            return repository.listJurisdictions().stream()
                    .filter(row -> "LOCAL-SANDBOX".equalsIgnoreCase(row.code()))
                    .filter(row -> "published".equalsIgnoreCase(row.status()))
                    .findFirst()
                    .map(row -> new JurisdictionResolution(row, null))
                    .orElseGet(() -> JurisdictionResolution.error(
                            404, "RISK_DISCLOSURE_JURISDICTION_NOT_CONFIGURED"));
        }
        String country = userId == null ? CountryCodeNormalizer.normalize(publicCountry) : accountCountry(userId);
        var activeJurisdictions = repository.listActiveJurisdictionCatalog().stream()
                .collect(java.util.stream.Collectors.toMap(
                        row -> row.code().toUpperCase(java.util.Locale.ROOT), row -> row.name(),
                        (first, ignored) -> first, LinkedHashMap::new));
        var jurisdictionsForRead = robot ? repository.listPublishedJurisdictionsForRead() : repository.listJurisdictions();
        List<DisclosureJurisdictionView> publishedJurisdictions = jurisdictionsForRead.stream()
                .filter(row -> activeJurisdictions.containsKey(row.code().toUpperCase(java.util.Locale.ROOT)))
                .filter(row -> "published".equalsIgnoreCase(row.status()))
                .map(row -> new DisclosureJurisdictionView(
                        row.code(), activeJurisdictions.get(row.code().toUpperCase(java.util.Locale.ROOT)),
                        row.countryCodes(), row.version(), row.status(), row.publishedAt(), row.affected(),
                        row.ackProgress(), row.blocked()))
                .toList();
        List<DisclosureJurisdictionView> matches = StringUtils.hasText(country) ? publishedJurisdictions.stream()
                .filter(row -> row.countryCodes().stream()
                        .map(CountryCodeNormalizer::normalize)
                        .anyMatch(country::equals))
                .toList() : List.of();
        if (matches.isEmpty() && (userId != null || robot)) {
            matches = publishedJurisdictions.stream()
                    .filter(row -> "SBV".equalsIgnoreCase(row.code()))
                    .toList();
        }
        if (matches.isEmpty()) return JurisdictionResolution.error(404, "RISK_DISCLOSURE_JURISDICTION_NOT_CONFIGURED");
        if (matches.size() > 1) return JurisdictionResolution.error(409, "RISK_DISCLOSURE_JURISDICTION_AMBIGUOUS");
        return new JurisdictionResolution(matches.get(0), null);
    }

    private String accountCountry(Long userId) {
        var countries = ackMapper.findUserCountries(userId);
        String savedCountry = countries == null ? null : countries.countryCode();
        if (savedCountry != null && savedCountry.trim().matches("\\+?[0-9]{1,4}")) {
            String dialingCountry = CountryCodeNormalizer.normalize(savedCountry);
            if (StringUtils.hasText(dialingCountry)) return dialingCountry;
        }
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        // The edge country belongs to the authenticated user making this request.
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && authentication != null && authentication.isAuthenticated()
                && authentication.getDetails() instanceof Map<?, ?> details
                && "USER".equals(details.get("subjectType"))
                && userId.toString().equals(String.valueOf(authentication.getPrincipal()))) {
            return CountryCodeNormalizer.normalize(GeoBlockEnforcementFilter.trustedCountry(attributes.getRequest()));
        }
        String profileCountry = countries == null ? null : countries.profileCountry();
        return CountryCodeNormalizer.normalize(StringUtils.hasText(profileCountry) ? profileCountry : savedCountry);
    }

    private boolean isStrictLocalSandbox() {
        return environment != null && environment.acceptsProfiles(Profiles.of("local-sandbox"));
    }

    private IssuedReadToken issueReadToken(Long userId, String jurisdiction, String version) {
        LocalDateTime issuedAt = now();
        LocalDateTime expiresAt = issuedAt.plusMinutes(ackProperties.boundedTokenTtlMinutes());
        ackMapper.deleteExpiredReadTokens(userId, issuedAt);
        for (int attempt = 0; attempt < 3; attempt++) {
            byte[] entropy = new byte[READ_TOKEN_BYTES];
            secureRandom.nextBytes(entropy);
            String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
            if (ackMapper.insertReadToken(hashToken(rawToken), userId, jurisdiction, version, expiresAt, issuedAt) > 0) {
                return new IssuedReadToken(rawToken, expiresAt);
            }
        }
        throw new IllegalStateException("RISK_DISCLOSURE_READ_TOKEN_ISSUE_FAILED");
    }

    private void recordBlockedOnce(
            Long userId, String jurisdiction, String version, String actionKey, String businessFlowId) {
        if (!StringUtils.hasText(businessFlowId)) return;
        String normalizedFlowId = businessFlowId.trim();
        if (ackMapper.recordBlockedIfAbsent(userId, jurisdiction, actionKey, normalizedFlowId, now()) == 1) {
            ackMapper.incrementBlocked(jurisdiction, now());
            publishUserEvent(
                    userId,
                    "DISCLOSURE_GATE", normalizedFlowId, "disclosure.gated_action_blocked",
                    Map.of(
                            "jurisdiction", jurisdiction,
                            "version", version,
                            "gated_action", actionKey,
                            "business_flow_id", normalizedFlowId));
        }
    }

    private void publishUserEvent(
            Long userId, String aggregateType, String aggregateId, String eventName, Map<String, Object> payload) {
        UserAttribution attribution = ackMapper.userAttribution(userId);
        if (attribution == null || attribution.accountAgeMonths() == null
                || !StringUtils.hasText(attribution.cohort())) {
            throw new IllegalStateException("DISCLOSURE_USER_ATTRIBUTION_MISSING");
        }
        String phase = StringUtils.hasText(attribution.phase())
                ? attribution.phase().trim().toUpperCase(Locale.ROOT) : "";
        if (!phase.matches("^P[1-6]$")) {
            throw new IllegalStateException("DISCLOSURE_USER_PHASE_INVALID");
        }
        eventOutboxService.publishUserEvent(
                aggregateType, aggregateId, eventName, userId, phase,
                attribution.accountAgeMonths(), attribution.cohort(), payload);
    }

    private String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void auditAcknowledgment(Long userId, AppRiskDisclosureView disclosure) {
        LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
        detail.put("jurisdiction", disclosure.jurisdiction());
        detail.put("version", disclosure.version());
        detail.put("confirmed", true);
        detail.put("minReadSeconds", ackProperties.boundedMinReadSeconds());
        auditLogService.recordRequired(AuditLogWriteRequest.builder()
                .action("I5_DISCLOSURE_ACKNOWLEDGED")
                .resourceType("DISCLOSURE_ACK")
                .resourceId(userId + ":" + disclosure.jurisdiction())
                .bizNo("i5:ack:" + userId + ":" + disclosure.jurisdiction() + ":" + disclosure.version())
                .userId(userId)
                .actorId(userId)
                .actorType("USER")
                .result("SUCCESS")
                .riskLevel("MEDIUM")
                .detail(detail)
                .build());
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private record IssuedReadToken(String rawToken, LocalDateTime expiresAt) {
    }

    private record ResolutionError(int code, String message) {
    }

    private record JurisdictionResolution(DisclosureJurisdictionView jurisdiction, ResolutionError error) {
        private static JurisdictionResolution error(int code, String message) {
            return new JurisdictionResolution(null, new ResolutionError(code, message));
        }
    }
}
