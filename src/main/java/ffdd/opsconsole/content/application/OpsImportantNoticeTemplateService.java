package ffdd.opsconsole.content.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.content.domain.ImportantNoticeContent;
import ffdd.opsconsole.content.domain.ImportantNoticeContent.Text;
import ffdd.opsconsole.content.domain.NotificationAudienceOption;
import ffdd.opsconsole.content.infrastructure.ImportantNoticeTemplateEntity;
import ffdd.opsconsole.content.mapper.ImportantNoticeTemplateMapper;
import ffdd.opsconsole.content.mapper.ImportantNoticeTemplateMapper.Counts;
import ffdd.opsconsole.market.application.GenesisCatalogService;
import ffdd.opsconsole.platform.application.PlatformExperienceConfigService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ApplicationService
@RequiredArgsConstructor
public class OpsImportantNoticeTemplateService {
    private static final String SCOPE = "I9_IMPORTANT_NOTICE_TEMPLATE_SAVE";
    private static final String STALE = "IMPORTANT_NOTICE_TEMPLATE_STALE_VERSION";
    private static final List<String> TEXT_FIELDS = List.of("title", "reward", "body", "note", "buttonLabel");
    private static final Pattern TOOL = Pattern.compile("(?iu:telegram|whats[ -]?app|zalo)|(?<![a-zA-Z])LINE(?![a-zA-Z])|电报|纸飞机");
    private static final Pattern VARIABLE = Pattern.compile("\\{[a-zA-Z_][a-zA-Z0-9_.]*}");
    private static final Pattern FUNDS_DETAIL = Pattern.compile(
            "(?iu)https?://|www\\.|(?:t|wa)\\.me/|@\\w|\\+?\\d{7,}|\\p{Sc}|\\d[\\d,.]*\\s*(?:USDT?|UVT|VND|元|đồng)"
                    + "|(?:USDT?|UVT|VND)\\s*\\d|奖励|奖金|\\b(?:rewards?|bonus|prize)\\b|phần thưởng");

    private final ImportantNoticeTemplateMapper mapper;
    private final SupportAdvisorLinks advisors;
    private final PlatformExperienceConfigService experience;
    private final PlatformConfigFacade config;
    private final GenesisCatalogService genesis;
    private final AdminIdempotencyService commands;
    private final AuditLogService audit;
    private final ObjectMapper json;

    public record Overview(List<Template> templates, int missingImCount, List<NotificationAudienceOption> pages,
                           List<String> requiredLanguages) {}

    public record Template(String eventKey, String category, boolean enabled, ImportantNoticeContent content,
                           String targetType, String imTool, String imLink, String pageRoute, int validDays,
                           long version, LocalDateTime enabledAt, Long updatedBy, String updatedByName,
                           String updatedByUsername, LocalDateTime updatedAt, long generatedUsers,
                           long shownUsers, long actedUsers) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResult<Overview> list() {
        Map<String, Counts> counts = new LinkedHashMap<>();
        mapper.counts(null).forEach(row -> counts.put(row.eventKey(), row));
        var templates = mapper.templates().stream().map(row -> view(row, counts.get(row.getEventKey()))).toList();
        return ApiResult.ok(new Overview(templates, advisors.missingCount(), pages(), experience.operatingLanguages()));
    }

    private List<NotificationAudienceOption> pages() {
        // Both clients redirect /pages/me/wallet to the profile. Genesis also has a preview-only state.
        var sharedPages = OpsNotificationCampaignService.campaignRoutes().stream().filter(page -> switch (page.value()) {
            case "/pages/team/team", "/pages/market/market" -> true;
            case "/pages/genesis/marketplace" -> config.activeValue("market.genesis.ops.showcase_enabled")
                    .map(String::trim).map(Boolean::parseBoolean).orElse(false) && genesis.marketOpen();
            default -> false;
        });
        return Stream.concat(sharedPages, Stream.of(
                new NotificationAudienceOption("/pages/me/devices", "我的 · 设备仓库"))).toList();
    }

    public ApiResult<?> save(String eventKey, String key, ObjectNode request) {
        String subject = AdminActorResolver.subjectId();
        if (subject == null) throw new BizException(403, "ADMIN_REQUIRED");
        long actor = Long.parseLong(subject);
        String hash;
        try {
            var payload = List.of(actor, eventKey, json.convertValue(request, Object.class));
            byte[] canonical = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(payload);
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("IMPORTANT_NOTICE_REQUEST_HASH_FAILED", ex);
        }
        // The command executor owns the transaction, including the template lock, audit and replay result.
        return commands.execute(SCOPE, key, hash, ApiResult.class, () -> saveOnce(actor, eventKey, key.trim(), request));
    }

    private ApiResult<?> saveOnce(long actor, String eventKey, String key, ObjectNode request) {
        String reason = request.path("reason").textValue();
        reason = reason == null ? "" : reason.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
        if (reason.length() < 8) return invalid("CONTENT_INCOMPLETE", "reason");
        if (reason.length() > 200) return invalid("TEXT_TOO_LONG", "reason");
        JsonNode version = request.path("expectedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong()) {
            return invalid("CONTENT_INCOMPLETE", "expectedVersion");
        }
        var row = mapper.lock(eventKey);
        if (row == null || !eventKey.equals(row.getEventKey())) return ApiResult.fail(404, "IMPORTANT_NOTICE_TEMPLATE_NOT_FOUND");
        if (version.longValue() != row.getVersion()) return ApiResult.fail(409, STALE);
        if (!request.path("enabled").isBoolean()) return invalid("CONTENT_INCOMPLETE", "enabled");
        boolean enabled = request.path("enabled").booleanValue();
        JsonNode days = request.path("validDays");
        if (!days.isIntegralNumber() || !days.canConvertToInt() || days.intValue() < 1 || days.intValue() > 30) {
            return invalid("DAYS_OUT_OF_RANGE", "validDays");
        }
        String target = request.path("targetType").textValue();
        String tool = request.path("imTool").asText(null);
        String link = request.path("imLink").asText(null);
        String route = request.path("pageRoute").asText(null);
        boolean funds = "FUNDS".equals(row.getCategory());
        if (target == null || !List.of("IM", "SUPPORT_CHAT", "PAGE").contains(target)
                || funds && !"SUPPORT_CHAT".equals(target)) return invalid("TARGET_NOT_ALLOWED", "targetType");
        if (!"IM".equals(target) && (tool != null || link != null)) {
            return invalid("TARGET_NOT_ALLOWED", tool != null ? "imTool" : "imLink");
        }
        if (!"PAGE".equals(target) && route != null) return invalid("TARGET_NOT_ALLOWED", "pageRoute");
        JsonNode input = request.path("content");
        if (!input.isObject()) return invalid("CONTENT_INCOMPLETE", "content.en.title");
        for (String language : InterfaceLanguages.BASE) {
            JsonNode text = input.get(language);
            if (text == null || text.isNull()) continue;
            if (!text.isObject()) return invalid("CONTENT_INCOMPLETE", "content." + language + ".title");
            for (String field : TEXT_FIELDS) {
                if (text.hasNonNull(field) && !text.path(field).isTextual()) {
                    return invalid("CONTENT_INCOMPLETE", "content." + language + "." + field);
                }
            }
        }
        ImportantNoticeContent content = json.convertValue(input, ImportantNoticeContent.class);
        Template before = view(row, null);
        boolean onlyClosing = before.enabled() && !enabled && before.content().equals(content)
                && before.validDays() == days.intValue() && target.equals(before.targetType())
                && Objects.equals(tool, before.imTool()) && Objects.equals(link, before.imLink())
                && Objects.equals(route, before.pageRoute());
        if (!onlyClosing) {
            if ("IM".equals(target)) {
                if (tool == null || tool.isBlank()) return invalid("CONTENT_INCOMPLETE", "imTool");
                if (link == null || link.isBlank()) return invalid("CONTENT_INCOMPLETE", "imLink");
            }
            if (!SupportAgentIm.valid(tool, link)) {
                return invalid("IM_LINK_INVALID", tool == null ? "imTool" : "imLink");
            }
            // An operator can still switch off an unchanged template after its destination closes.
            if ("PAGE".equals(target) && pages().stream().noneMatch(page -> page.value().equals(route))) {
                return invalid("PAGE_NOT_ALLOWED", "pageRoute");
            }
            List<String> required = experience.operatingLanguages();
            boolean hasReward = false;
            String firstMissingReward = null;
            for (String language : InterfaceLanguages.BASE) {
                Text copy = content.original(language);
                if (copy.empty() && !"en".equals(language) && !required.contains(language)) continue;
                String prefix = "content." + language + ".";
                if (funds && !copy.reward().isEmpty()) return invalid("REWARD_NOT_ALLOWED", prefix + "reward");
                if (copy.title().isEmpty()) return invalid("CONTENT_INCOMPLETE", prefix + "title");
                if (copy.body().isEmpty()) return invalid("CONTENT_INCOMPLETE", prefix + "body");
                if (copy.buttonLabel().isEmpty()) return invalid("CONTENT_INCOMPLETE", prefix + "buttonLabel");
                if (!copy.reward().isEmpty()) hasReward = true;
                else if (firstMissingReward == null) firstMissingReward = prefix + "reward";
                for (String field : TEXT_FIELDS) {
                    String value = switch (field) {
                        case "title" -> copy.title();
                        case "reward" -> copy.reward();
                        case "body" -> copy.body();
                        case "note" -> copy.note();
                        default -> copy.buttonLabel();
                    };
                    if (!"zh".equals(language)) AppDisplayText.requireNoHan(prefix + field, value);
                    int limit = switch (field) {
                        case "title" -> "zh".equals(language) ? 14 : 28;
                        case "reward" -> "zh".equals(language) ? 16 : 32;
                        case "buttonLabel" -> "zh".equals(language) ? 12 : 24;
                        default -> "zh".equals(language) ? 40 : 80;
                    };
                    if (value.length() > limit) return invalid("TEXT_TOO_LONG", prefix + field);
                    if (VARIABLE.matcher(value).find()
                            || (funds || "buttonLabel".equals(field)) && TOOL.matcher(value).find()
                            || funds && FUNDS_DETAIL.matcher(value).find()) {
                        return invalid("CONTENT_INCOMPLETE", prefix + field);
                    }
                }
            }
            if (hasReward && firstMissingReward != null) return invalid("CONTENT_INCOMPLETE", firstMissingReward);
        }
        if (mapper.save(eventKey, before.version(), enabled, encode(content), target, tool, link, route,
                days.intValue(), actor) != 1) throw new BizException(409, STALE);
        if (before.enabled() && !enabled) mapper.closePending(eventKey);
        Template saved = view(mapper.lock(eventKey), mapper.counts(eventKey).stream().findFirst().orElse(null));
        recordChanges(actor, key, reason, before, saved);
        return ApiResult.ok(saved);
    }

    private ApiResult<?> invalid(String reason, String field) {
        return ApiResult.fail(422, "IMPORTANT_NOTICE_TEMPLATE_INVALID", Map.of("reason", reason, "field", field));
    }

    private Template view(ImportantNoticeTemplateEntity row, Counts stats) {
        try {
            return new Template(row.getEventKey(), row.getCategory(), row.isEnabled(),
                    json.readValue(row.getContentJson(), ImportantNoticeContent.class), row.getTargetType(),
                    row.getImTool(), row.getImLink(), row.getPageRoute(), row.getValidDays(), row.getVersion(),
                    row.getEnabledAt(), row.getUpdatedBy(), row.getUpdatedByName(), row.getUpdatedByUsername(),
                    row.getUpdatedAt(),
                    stats == null ? 0 : stats.generatedUsers(),
                    stats == null ? 0 : stats.shownUsers(), stats == null ? 0 : stats.actedUsers());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("IMPORTANT_NOTICE_CONTENT_INVALID", ex);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("IMPORTANT_NOTICE_SERIALIZATION_FAILED", ex);
        }
    }

    private Map<String, Object> snapshot(Template template) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("version", template.version());
        fields.put("enabled", template.enabled());
        fields.put("enabledAt", template.enabledAt());
        fields.put("validDays", template.validDays());
        fields.put("targetType", template.targetType());
        fields.put("imTool", template.imTool());
        fields.put("imLink", template.imLink());
        fields.put("pageRoute", template.pageRoute());
        fields.put("content", template.content());
        return fields;
    }

    private void recordChanges(long actor, String key, String reason, Template before, Template after) {
        var previous = snapshot(before);
        var next = snapshot(after);
        var detail = Map.of("idempotencyKey", key, "reason", reason, "before", previous, "after", next);
        // The audit writer clips at 4096 including its own metadata. Keep long translations readable.
        if (encode(detail).length() > 3200) {
            previous.remove("content");
            next.remove("content");
            for (String language : InterfaceLanguages.BASE) {
                Text oldText = before.content().original(language);
                Text newText = after.content().original(language);
                if (!oldText.equals(newText)) {
                    record(actor, after.eventKey(), "I9_IMPORTANT_NOTICE_TEMPLATE_TEXT_CHANGED",
                            Map.of("idempotencyKey", key, "reason", reason, "version", after.version(),
                                    "language", language, "before", oldText, "after", newText));
                }
            }
        }
        record(actor, after.eventKey(), "I9_IMPORTANT_NOTICE_TEMPLATE_SAVED", detail);
    }

    private void record(long actor, String eventKey, String action, Map<String, ?> detail) {
        audit.recordRequired(AuditLogWriteRequest.builder().action(action).resourceType("IMPORTANT_NOTICE_TEMPLATE")
                .resourceId(eventKey).bizNo(eventKey).actorType("ADMIN").actorId(actor)
                .actorUsername(AdminActorResolver.resolve(null)).result("SUCCESS").riskLevel("MEDIUM")
                .detail(detail).build());
    }
}
