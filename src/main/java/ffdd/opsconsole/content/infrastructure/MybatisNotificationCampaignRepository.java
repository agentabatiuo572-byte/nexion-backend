package ffdd.opsconsole.content.infrastructure;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import ffdd.opsconsole.content.domain.NotificationCampaignRepository;
import ffdd.opsconsole.content.domain.NotificationCampaignRow;
import ffdd.opsconsole.content.domain.NotificationTranslation;
import ffdd.opsconsole.content.domain.NotificationAudienceTarget;
import ffdd.opsconsole.content.domain.NotificationCapRuleView;
import ffdd.opsconsole.content.domain.AppNotificationPage;
import ffdd.opsconsole.content.domain.AppNotificationView;
import ffdd.opsconsole.content.domain.NotificationActionReceipt;
import ffdd.opsconsole.content.domain.NotificationEventFact;
import ffdd.opsconsole.content.dto.NotificationCampaignCreateRequest;
import ffdd.opsconsole.content.dto.NotificationCampaignDraftRequest;
import ffdd.opsconsole.content.mapper.NotificationCampaignMapper;
import ffdd.opsconsole.content.mapper.NotificationCapRuleMapper;
import ffdd.opsconsole.shared.i18n.AppDisplayText;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Repository
@RequiredArgsConstructor
public class MybatisNotificationCampaignRepository implements NotificationCampaignRepository {
    private final NotificationCampaignMapper campaignMapper;
    private final NotificationCapRuleMapper capRuleMapper;

    @Override
    public void ensureSeedData(LocalDateTime now) {
        // Business rows must come from MySQL writes, not read-time demo seeds.
    }

    @Override
    public List<NotificationCampaignRow> listCampaigns() {
        return campaignMapper.selectList(new LambdaQueryWrapper<NotificationCampaignEntity>()
                        .eq(NotificationCampaignEntity::getIsDeleted, 0)
                        .orderByDesc(NotificationCampaignEntity::getCreatedAt)
                        .orderByDesc(NotificationCampaignEntity::getId))
                .stream()
                .map(this::toRow)
                .toList();
    }

    @Override
    public List<CampaignDeliveryFacts> campaignDeliveryFacts(LocalDateTime asOf, LocalDateTime weekFrom) {
        return campaignMapper.campaignDeliveryFacts(asOf, weekFrom);
    }

    @Override
    public Optional<NotificationCampaignRow> findCampaign(String campaignNo) {
        return Optional.ofNullable(findEntity(campaignNo)).map(this::toRow);
    }

    @Override
    public NotificationCampaignRow createCampaign(String campaignNo, NotificationCampaignCreateRequest request, long estimatedAudience, LocalDateTime now) {
        NotificationCampaignEntity entity = new NotificationCampaignEntity();
        entity.setCampaignNo(campaignNo);
        entity.setName(request.name().trim());
        entity.setKind(request.kind().trim().toLowerCase(Locale.ROOT));
        entity.setTier(request.tier().trim().toLowerCase(Locale.ROOT));
        entity.setAudience(encodeAudience(request.audienceTarget()));
        entity.setReachLabel(String.valueOf(estimatedAudience));
        entity.setStatus("DRAFT");
        entity.setScheduleText("-");
        entity.setSentLabel("-");
        entity.setReadLabel("-");
        entity.setTranslationsJson(NotificationTranslation.json(request.translations()));
        entity.setBodyEn(notificationBody(request.titleEn(), request.bodyEn()));
        entity.setBodyZh(notificationBody(request.titleZh(), request.bodyZh()));
        entity.setBodyVi(notificationBody(request.titleVi(), request.bodyVi()));
        entity.setSwipeTo("-");
        entity.setCtaLabel(text(request.ctaLabel()));
        entity.setCtaHref(text(request.ctaHref()));
        entity.setBudgetUsd(request.budget());
        entity.setCreatedBy(operator(request.operator()));
        entity.setLastOperator(operator(request.operator()));
        entity.setRevision(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        campaignMapper.insert(entity);
        return findCampaign(campaignNo).orElse(toRow(entity));
    }

    @Override
    public boolean updateDraft(
            String campaignNo,
            NotificationCampaignDraftRequest request,
            long estimatedAudience,
            long expectedRevision,
            LocalDateTime now) {
        return campaignMapper.updateDraftIfRevision(
                campaignNo,
                request.name().trim(),
                request.kind().trim().toLowerCase(Locale.ROOT),
                request.tier().trim().toLowerCase(Locale.ROOT),
                encodeAudience(request.audienceTarget()),
                String.valueOf(estimatedAudience),
                notificationBody(request.titleEn(), request.bodyEn()),
                notificationBody(request.titleZh(), request.bodyZh()),
                notificationBody(request.titleVi(), request.bodyVi()),
                NotificationTranslation.json(request.translations()),
                text(request.ctaLabel()),
                text(request.ctaHref()),
                request.budget(),
                operator(request.operator()),
                expectedRevision,
                now) == 1;
    }

    @Override
    public long estimateAudience(NotificationAudienceTarget target, String currentPhase, LocalDateTime now) {
        if (!phaseMatches(target, currentPhase)) {
            return 0L;
        }
        return campaignMapper.countAudience(target.language(), target.registrationDaysMin(), now);
    }

    @Override
    public boolean deleteDraft(String campaignNo, long expectedRevision, LocalDateTime now) {
        return campaignMapper.softDeleteDraft(campaignNo, expectedRevision, now) > 0;
    }

    @Override
    public boolean scheduleDraft(String campaignNo, String schedule, String operator, long expectedRevision, LocalDateTime now) {
        return campaignMapper.scheduleDraftIfRevision(
                campaignNo, schedule, operator(operator), expectedRevision, now) == 1;
    }

    @Override
    public void updateStatus(String campaignNo, String status, String schedule, String operator, LocalDateTime now) {
        NotificationCampaignEntity entity = findEntity(campaignNo);
        if (entity == null) {
            return;
        }
        entity.setStatus(status);
        if (StringUtils.hasText(schedule)) {
            entity.setScheduleText(schedule.trim());
        }
        entity.setLastOperator(operator(operator));
        entity.setRevision(revision(entity) + 1);
        entity.setUpdatedAt(now);
        campaignMapper.updateById(entity);
    }

    @Override
    public int dispatchCampaignNotification(String campaignNo, String bizNo, String currentPhase, String trigger, String operator, LocalDateTime now) {
        NotificationCampaignEntity entity = findEntity(campaignNo);
        if (entity == null || "CANCELLED".equalsIgnoreCase(entity.getStatus())) {
            return 0;
        }
        NotificationAudienceTarget target = decodeAudience(entity.getAudience());
        if (!phaseMatches(target, currentPhase)) {
            return 0;
        }
        String bodyEn = entity.getBodyEn();
        String bodyVi = localizedBody(entity.getBodyVi(), bodyEn);
        String ctaLabel = text(entity.getCtaLabel());
        var translations = new java.util.HashMap<>(NotificationTranslation.read(entity.getTranslationsJson()));
        translations.replaceAll((language, translation) -> AppDisplayText.containsHan(translation.ctaLabel())
                ? new NotificationTranslation(translation.title(), translation.body(), "") : translation);
        if (AppDisplayText.containsHan(ctaLabel)) {
            var english = translations.get("en");
            if (english == null || english.ctaLabel().isBlank()) {
                translations.put("en", new NotificationTranslation("", "", "View details"));
            }
        }
        int inserted = campaignMapper.insertLocalizedCampaignNotifications(
                bizNo,
                entity.getKind(),
                entity.getTier(),
                target.language(),
                target.registrationDaysMin(),
                localizedTitle(entity.getBodyZh(), entity.getName()),
                localizedContent(entity.getBodyZh()),
                localizedTitle(bodyVi, "UVEL notification"),
                localizedBody(localizedContent(bodyVi), "Open UVEL to view your notification."),
                localizedTitle(bodyEn, "UVEL notification"),
                localizedBody(localizedContent(bodyEn), "Open UVEL to view your notification."),
                NotificationTranslation.json(translations),
                ctaLabel,
                text(entity.getCtaHref()),
                now);
        campaignMapper.markCampaignNotificationsDelivered(bizNo, now);
        return inserted;
    }

    @Override
    public int countNotificationsByBizNo(String bizNo) {
        return campaignMapper.countNotificationsByBizNo(bizNo);
    }

    @Override
    public List<NotificationEventFact> listNotificationEventFactsByBizNo(
            String bizNo, String currentPhase, LocalDateTime now) {
        return campaignMapper.selectNotificationEventFactsByBizNo(bizNo, currentPhase, now);
    }

    @Override
    public List<String> listDueScheduledCampaignNos(LocalDateTime now, int limit) {
        return campaignMapper.selectDueScheduledCampaignNos(now, Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public boolean claimScheduled(String campaignNo, LocalDateTime now) {
        return campaignMapper.claimScheduled(campaignNo, now) > 0;
    }

    @Override
    public boolean claimForImmediateDispatch(String campaignNo, long expectedRevision, LocalDateTime now) {
        return campaignMapper.claimForImmediateDispatch(campaignNo, expectedRevision, now) > 0;
    }

    @Override
    public boolean cancelScheduled(String campaignNo, String operator, long expectedRevision, LocalDateTime now) {
        return campaignMapper.cancelScheduled(campaignNo, operator(operator), expectedRevision, now) > 0;
    }

    @Override
    public void completeDispatch(String campaignNo, String status, int sentCount, String schedule, String operator, LocalDateTime now) {
        NotificationCampaignEntity entity = findEntity(campaignNo);
        if (entity == null) {
            return;
        }
        entity.setStatus(status);
        entity.setSentLabel(String.valueOf(Math.max(0, sentCount)));
        entity.setReachLabel(String.valueOf(Math.max(0, sentCount)));
        entity.setScheduleText(schedule);
        entity.setLastOperator(operator(operator));
        entity.setRevision(revision(entity) + 1);
        entity.setUpdatedAt(now);
        campaignMapper.updateById(entity);
    }

    @Override
    public int recoverStaleSending(LocalDateTime staleBefore, LocalDateTime now) {
        return campaignMapper.recoverStaleSending(staleBefore, now);
    }

    @Override
    public void applyRetention(LocalDateTime now) {
        applyRetention(null, now);
    }

    @Override
    public void applyRetentionForUser(Long userId) {
        applyRetention(userId, LocalDateTime.now());
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AppNotificationPage pageUserNotifications(Long userId, Long cursorId, String priority, int limit, String category) {
        List<AppNotificationView> rows = campaignMapper.selectUserNotifications(
                        userId, cursorId, priority, Math.max(1, Math.min(limit, 100)) + 1, category).stream()
                .map(NotificationCampaignMapper.NotificationPageRow::view)
                .toList();
        boolean hasMore = rows.size() > limit;
        List<AppNotificationView> items = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = hasMore && !items.isEmpty()
                ? String.valueOf(items.get(items.size() - 1).id())
                : null;
        if (items.stream().anyMatch(MybatisNotificationCampaignRepository::hasLegacyNovaCopy)) {
            String language = InterfaceLanguages.baseCode(campaignMapper.notificationReaderLanguage(userId));
            if (!"zh".equals(language)) {
                boolean vietnamese = "vi".equals(language);
                items = items.stream().map(item -> localizeHistoricalCopy(item, vietnamese)).toList();
            }
        }
        var counts = campaignMapper.countUnreadForUser(userId);
        return new AppNotificationPage(List.copyOf(items), nextCursor, counts.unread(), counts.actionableUnread());
    }

    private static boolean hasLegacyNovaCopy(AppNotificationView item) {
        return switch (item.kind()) {
            case "nova_market", "nova_welcome", "nova_dailysummary" ->
                    AppDisplayText.containsHan(item.title()) || AppDisplayText.containsHan(item.body())
                            || AppDisplayText.containsHan(item.ctaLabel());
            default -> false;
        };
    }

    private static AppNotificationView localizeHistoricalCopy(AppNotificationView item, boolean vietnamese) {
        if (!hasLegacyNovaCopy(item)) return item;
        String title = item.title();
        String body = item.body();
        // Match the original I2 seed copy. Published templates may have been edited since delivery.
        if ("nova_market".equals(item.kind())) {
            if ("市场动态".equals(title)) title = vietnamese ? "Diễn biến thị trường" : "Market update";
            if ("UVT 市场出现了值得关注的新变化。".equals(body) || "NEX 市场出现了值得关注的新变化。".equals(body)) {
                body = vietnamese ? "Thị trường UVT vừa có thay đổi đáng chú ý."
                        : "There is a notable change in the UVT market.";
            }
        } else if ("nova_welcome".equals(item.kind())) {
            if ("欢迎来到 UVEL".equals(title) || "欢迎来到 Nexion".equals(title) || "欢迎来到 NexGrid".equals(title)) {
                title = vietnamese ? "Chào mừng đến UVEL" : "Welcome to UVEL";
            }
            if ("从第一项收益任务开始了解平台。".equals(body)) {
                body = vietnamese ? "Hãy bắt đầu với nhiệm vụ thu nhập đầu tiên." : "Start with your first earning task.";
            }
        } else if ("nova_dailysummary".equals(item.kind())) {
            if ("今日收益总结".equals(title)) title = vietnamese ? "Tổng kết thu nhập hôm nay" : "Daily earning summary";
            if ("查看今天的任务和收益进度。".equals(body)) {
                body = vietnamese ? "Xem tiến độ nhiệm vụ và thu nhập hôm nay."
                        : "Review today’s task and earning progress.";
            }
        }
        String ctaLabel = item.ctaLabel();
        if (("查看".equals(ctaLabel) || "查看详情".equals(ctaLabel)) && item.ctaHref() != null) {
            ctaLabel = vietnamese ? "Xem chi tiết" : "View details";
        }
        return new AppNotificationView(item.id(), item.kind(), item.priority(), title, body, ctaLabel,
                item.ctaHref(), item.createdAt(), item.readAt(), item.earning());
    }

    @Override
    public boolean markNotificationRead(Long userId, Long notificationId) {
        return campaignMapper.markUserNotificationRead(userId, notificationId) > 0;
    }

    @Override
    public Optional<NotificationEventFact> lockNotificationEventFact(Long userId, Long notificationId) {
        return Optional.ofNullable(campaignMapper.lockNotificationEventFact(userId, notificationId));
    }

    @Override
    public List<NotificationEventFact> lockUnreadNotificationEventFacts(Long userId) {
        return campaignMapper.lockUnreadNotificationEventFacts(userId);
    }

    @Override
    public Optional<NotificationActionReceipt> findNotificationActionReceipt(String idempotencyKey) {
        return Optional.ofNullable(campaignMapper.findNotificationActionReceipt(idempotencyKey));
    }

    @Override
    public boolean recordNotificationAction(
            Long userId, Long notificationId, String action, String route, String idempotencyKey) {
        return campaignMapper.insertNotificationActionReceipt(
                userId, notificationId, action, route, idempotencyKey) > 0;
    }

    @Override
    public int markAllNotificationsRead(Long userId, List<Long> notificationIds) {
        if (notificationIds == null || notificationIds.isEmpty()) return 0;
        return campaignMapper.markAllUserNotificationsRead(userId, notificationIds);
    }

    @Override
    public int clearReadNotifications(Long userId) {
        return campaignMapper.clearReadUserNotifications(userId);
    }

    @Override
    public List<NotificationCapRuleView> listCapRules() {
        return capRuleMapper.selectList(new LambdaQueryWrapper<NotificationCapRuleEntity>()
                        .eq(NotificationCapRuleEntity::getIsDeleted, 0)
                        .eq(NotificationCapRuleEntity::getStatus, 1)
                        .orderByAsc(NotificationCapRuleEntity::getSortOrder)
                        .orderByAsc(NotificationCapRuleEntity::getId))
                .stream()
                .map(this::toCapView)
                .toList();
    }

    @Override
    public Optional<NotificationCapRuleView> findCapRule(String tier) {
        return Optional.ofNullable(findCapEntity(tier)).map(this::toCapView);
    }

    @Override
    public boolean updateCapRuleIfCurrent(
            String tier,
            String cap,
            String expectedCap,
            String operator,
            LocalDateTime now) {
        return capRuleMapper.updateIfCurrent(
                tier,
                cap.trim(),
                expectedCap.trim(),
                operator(operator),
                now) == 1;
    }

    private NotificationCampaignEntity findEntity(String campaignNo) {
        return campaignMapper.selectOne(new LambdaQueryWrapper<NotificationCampaignEntity>()
                .eq(NotificationCampaignEntity::getCampaignNo, campaignNo)
                .eq(NotificationCampaignEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
    }

    private NotificationCapRuleEntity findCapEntity(String tier) {
        return capRuleMapper.selectOne(new LambdaQueryWrapper<NotificationCapRuleEntity>()
                .eq(NotificationCapRuleEntity::getTier, tier)
                .eq(NotificationCapRuleEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
    }

    private NotificationCampaignRow toRow(NotificationCampaignEntity entity) {
        NotificationAudienceTarget target = decodeAudience(entity.getAudience());
        return new NotificationCampaignRow(
                entity.getCampaignNo(),
                entity.getName(),
                entity.getKind(),
                entity.getTier(),
                audienceLabel(target),
                entity.getReachLabel(),
                toViewStatus(entity.getStatus()),
                entity.getScheduleText(),
                entity.getSentLabel(),
                entity.getReadLabel(),
                entity.getBodyEn(),
                entity.getBodyZh(),
                StringUtils.hasText(entity.getBodyVi()) ? entity.getBodyVi() : entity.getBodyZh(),
                entity.getSwipeTo(),
                entity.getBudgetUsd(),
                target,
                text(entity.getCtaLabel()),
                text(entity.getCtaHref()),
                revision(entity), NotificationTranslation.read(entity.getTranslationsJson()));
    }

    private NotificationCapRuleView toCapView(NotificationCapRuleEntity entity) {
        String tier = entity.getTier().toLowerCase(Locale.ROOT);
        String cap = String.valueOf(numericCap(entity.getCapLabel(), defaultCap(tier)));
        // The retention query keeps the newest rows; legacy database policy text may still say LIFO.
        String policy = switch (tier) {
            case "high" -> "每用户保留最新 " + cap + " 条高优通知，超出部分淘汰最旧记录（按创建时间从早到晚）";
            case "normal" -> "每用户保留最新 " + cap + " 条常规通知，超出部分淘汰最旧记录（按创建时间从早到晚）";
            case "low" -> "每用户保留最新 " + cap + " 条低优通知，超出部分淘汰最旧记录；且超过 48 小时自动淘汰";
            default -> entity.getPolicy();
        };
        return new NotificationCapRuleView(
                entity.getTier(),
                entity.getCapLabel(),
                policy,
                entity.getLocked() != null && entity.getLocked() == 1);
    }

    private String toViewStatus(String status) {
        return StringUtils.hasText(status) ? status.trim().toLowerCase(Locale.ROOT).replace('_', '-') : "draft";
    }

    private String notificationBody(String title, String content) {
        return title.trim() + "\n" + content.trim();
    }

    private String encodeAudience(NotificationAudienceTarget target) {
        return String.join("|", target.phaseMin(), target.phaseMax(), target.language(), String.valueOf(target.registrationDaysMin()));
    }

    private NotificationAudienceTarget decodeAudience(String value) {
        if (StringUtils.hasText(value)) {
            String[] parts = value.split("\\|", -1);
            if (parts.length == 4) {
                try {
                    return new NotificationAudienceTarget(parts[0], parts[1], parts[2], Integer.parseInt(parts[3]));
                } catch (NumberFormatException ignored) {
                    // Legacy labels fall back to the full-audience structure below.
                }
            }
        }
        return new NotificationAudienceTarget("P1", "P6", "all", 0);
    }

    private String audienceLabel(NotificationAudienceTarget target) {
        String language = switch (target.language()) {
            case "zh" -> "中文";
            case "vi" -> "越南语";
            case "en" -> "英文";
            case "all" -> "全语言";
            default -> target.language();
        };
        return "%s～%s · %s · 注册大于 %d 天".formatted(
                target.phaseMin(), target.phaseMax(), language, target.registrationDaysMin());
    }

    private boolean phaseMatches(NotificationAudienceTarget target, String currentPhase) {
        int current = phaseIndex(currentPhase);
        return current >= phaseIndex(target.phaseMin()) && current <= phaseIndex(target.phaseMax());
    }

    private int phaseIndex(String phase) {
        if (!StringUtils.hasText(phase) || !phase.trim().toUpperCase(Locale.ROOT).matches("P[1-6]")) {
            return -1;
        }
        return phase.trim().charAt(1) - '1';
    }

    private String localizedBody(String value, String fallback) {
        return StringUtils.hasText(value) ? value : fallback;
    }

    private String localizedTitle(String combined, String fallback) {
        if (!StringUtils.hasText(combined)) {
            return fallback;
        }
        int newline = combined.indexOf('\n');
        String title = newline < 0 ? combined : combined.substring(0, newline);
        return StringUtils.hasText(title) ? title.trim() : fallback;
    }

    private String localizedContent(String combined) {
        if (!StringUtils.hasText(combined)) {
            return "";
        }
        int newline = combined.indexOf('\n');
        return newline < 0 ? combined.trim() : combined.substring(newline + 1).trim();
    }

    private String operator(String operator) {
        return StringUtils.hasText(operator) ? operator.trim() : "system";
    }

    private long revision(NotificationCampaignEntity entity) {
        return entity.getRevision() == null ? 0L : entity.getRevision();
    }

    private void applyRetention(Long userId, LocalDateTime now) {
        // Independent from every priority cap and from I3 locked/configured values.
        campaignMapper.pruneEarningOverCap(30, userId);
        for (NotificationCapRuleView rule : listCapRules()) {
            if (rule.locked() || "critical".equalsIgnoreCase(rule.tier())) {
                continue;
            }
            int cap = numericCap(rule.cap(), defaultCap(rule.tier()));
            campaignMapper.pruneNotificationsOverCap(rule.tier().toLowerCase(Locale.ROOT), cap, userId);
        }
        campaignMapper.expireLowPriorityNotifications(now.minusHours(48), userId);
    }

    private int numericCap(String value, int fallback) {
        if (!StringUtils.hasText(value)) return fallback;
        String digits = value.replaceFirst("^\\D*(\\d+).*$", "$1");
        if (!StringUtils.hasText(digits)) return fallback;
        try {
            return Math.max(1, Math.min(Integer.parseInt(digits), 10000));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private int defaultCap(String tier) {
        return switch (tier.toLowerCase(Locale.ROOT)) {
            case "high" -> 50;
            case "low" -> 30;
            default -> 200;
        };
    }

    private String text(String value) {
        return StringUtils.hasText(value) ? value.trim() : "";
    }

}
