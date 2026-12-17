package ffdd.opsconsole.content.infrastructure;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.content.domain.I18nHardcodedFindingView;
import ffdd.opsconsole.content.domain.I18nCopyQuality;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.content.domain.I18nIntegrityIssueView;
import ffdd.opsconsole.content.domain.I18nLearningRepository;
import ffdd.opsconsole.content.domain.I18nMessagePairView;
import ffdd.opsconsole.content.domain.MessageTranslations;
import ffdd.opsconsole.content.domain.I18nNamespaceView;
import ffdd.opsconsole.content.domain.LearningCourseView;
import ffdd.opsconsole.content.domain.LearningCourseVersionView;
import ffdd.opsconsole.content.domain.LearningQuizQuestionView;
import ffdd.opsconsole.content.domain.TutorialRewardRange;
import ffdd.opsconsole.content.dto.LearningCourseUpsertRequest;
import ffdd.opsconsole.content.dto.LearningQuizQuestionRequest;
import ffdd.opsconsole.content.mapper.HelpArticleMapper;
import ffdd.opsconsole.content.mapper.AppLearningMapper;
import ffdd.opsconsole.content.mapper.I18nHardcodedFindingMapper;
import ffdd.opsconsole.content.mapper.I18nIntegrityIssueMapper;
import ffdd.opsconsole.content.mapper.I18nMessageMapper;
import ffdd.opsconsole.content.mapper.I18nMessageVersionMapper;
import ffdd.opsconsole.content.mapper.I18nNamespaceMapper;
import ffdd.opsconsole.content.mapper.LearningCourseVersionMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

@Repository
@RequiredArgsConstructor
public class MybatisI18nLearningRepository implements I18nLearningRepository {
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{[a-zA-Z0-9_.-]+}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<IssueSeed> ISSUE_SEEDS = List.of(
            issue("missing-zh", "缺镜像 (zh)", 3, "marketing.referral.tagline\nwallet.lowBalance\ntrust.heroSub", 10),
            issue("missing-en", "缺镜像 (en)", 1, "genesis.dividendNote", 20),
            issue("placeholder", "占位符不匹配", 2, "milestones.earnCross({n} 词序异常)\nmarketing.bundle.cta({amount} 缺失)", 30),
            issue("hardcoded", "疑似硬编码", 4, "store/bundle\nwallet空态\nteam邀请卡\nearn任务角标", 40));

    private static final List<FindingSeed> FINDING_SEEDS = List.of(
            finding("app/store/bundle-card", "Bundle bonus today", "marketing.bundle.bonus", 10),
            finding("app/wallet/empty-state", "No balance yet", "wallet.emptyState.title", 20),
            finding("app/team/invite-card", "Invite friends to earn", "team.invite.cardTitle", 30),
            finding("app/earn/task-chip", "Daily task", "earn.task.dailyChip", 40));

    private static final List<CourseSeed> COURSE_SEEDS = List.of(
            course("what-is-nexion", "什么是 UVEL", "What is UVEL", "Basics", "Article", "Beginner", "6 min", "10", true, 10),
            course("how-devices-earn", "设备如何产生收益", "How devices earn", "Basics", "Video", "Beginner", "8 min", "12", false, 20),
            course("wallet-basics", "钱包基础", "Wallet basics", "Basics", "Article", "Beginner", "5 min", "10", false, 30),
            course("quests-101", "任务入门", "Quests 101", "Earn", "Hands-on", "Beginner", "7 min", "15", false, 40),
            course("staking-explained", "锁仓说明", "Staking explained", "Earn", "Article", "Intermediate", "9 min", "20", false, 50),
            course("royalty-network", "版税网络", "Royalty network", "Team", "Video", "Intermediate", "10 min", "25", false, 60),
            course("build-your-team", "搭建团队", "Build your team", "Team", "Hands-on", "Beginner", "8 min", "18", false, 70),
            course("v-rank-path", "V 等级路径", "V-Rank path", "Team", "Article", "Intermediate", "9 min", "22", false, 80),
            course("ambassador-track", "大使成长路径", "Ambassador track", "Team", "Video", "Advanced", "12 min", "30", false, 90),
            course("genesis-nodes", "Genesis 节点", "Genesis nodes", "Wealth", "Article", "Advanced", "11 min", "40", false, 100),
            course("nex-tokenomics", "UVT 经济模型", "UVT tokenomics", "Wealth", "Video", "Intermediate", "10 min", "28", false, 110),
            course("reinvest-strategy", "复投策略", "Reinvest strategy", "Wealth", "Hands-on", "Intermediate", "9 min", "35", false, 120),
            course("2fa-setup", "设置 2FA", "Set up 2FA", "Security", "Hands-on", "Beginner", "4 min", "10", false, 140),
            course("proof-of-compute", "算力证明", "Proof of compute", "Security", "Video", "Advanced", "13 min", "32", false, 150));

    private final I18nNamespaceMapper namespaceMapper;
    private final I18nMessageMapper messageMapper;
    private final I18nMessageVersionMapper messageVersionMapper;
    private final I18nIntegrityIssueMapper integrityIssueMapper;
    private final I18nHardcodedFindingMapper hardcodedFindingMapper;
    private final HelpArticleMapper helpArticleMapper;
    private final LearningCourseVersionMapper courseVersionMapper;
    private final AppLearningMapper appLearningMapper;

    @Override
    public void ensureSeedData(LocalDateTime now) {
        // Business rows must come from MySQL writes, not read-time demo seeds.
    }

    @Override
    public List<I18nNamespaceView> listNamespaces() {
        return listNamespaces(messageCatalog());
    }

    @Override
    public Optional<OverviewRows> overviewRows(MessageCatalog catalog) {
        Map<String, NamespaceMetadata> configured = new LinkedHashMap<>();
        List<I18nIntegrityIssueView> issues = new ArrayList<>();
        List<I18nHardcodedFindingView> findings = new ArrayList<>();
        for (var row : namespaceMapper.overviewMetadata()) {
            switch (row.rowKind()) {
                case "namespace" -> configured.put(row.code(), new NamespaceMetadata(row.label(), row.details()));
                case "issue" -> issues.add(new I18nIntegrityIssueView(row.code(), row.label(), value(row.issueCount()),
                        splitSamples(row.details()), normalizedStatus(row.status())));
                case "finding" -> findings.add(new I18nHardcodedFindingView(row.code(), row.label(), row.details(),
                        normalizedStatus(row.status())));
                default -> throw new IllegalStateException("Unknown i18n metadata row: " + row.rowKind());
            }
        }
        var namespaces = namespaceViews(catalog, configured);
        var courses = listCourses(catalog);
        var summary = appLearningMapper.overviewSummary(TutorialRewardRange.CONFIG_KEY);
        return Optional.of(new OverviewRows(namespaces, issues, findings, courses, summary.weeklyReward(),
                TutorialRewardRange.fromConfig(Optional.ofNullable(summary.rewardRangeConfig())), summary.latestScanAt()));
    }

    private record NamespaceMetadata(String variants, String lastChange) {}

    @Override
    public List<I18nNamespaceView> listNamespaces(MessageCatalog catalog) {
        Map<String, NamespaceMetadata> configured = new LinkedHashMap<>();
        namespaceMapper.selectList(new LambdaQueryWrapper<I18nNamespaceEntity>()
                        .eq(I18nNamespaceEntity::getIsDeleted, 0)
                        .eq(I18nNamespaceEntity::getStatus, 1))
                .forEach(row -> configured.put(row.getNamespaceCode(),
                        new NamespaceMetadata(row.getVariants(), row.getLastChange())));
        return namespaceViews(catalog, configured);
    }

    private List<I18nNamespaceView> namespaceViews(MessageCatalog catalog, Map<String, NamespaceMetadata> configured) {
        Map<String, List<I18nMessagePairView>> grouped = new java.util.TreeMap<>();
        for (I18nMessagePairView message : catalog.current().values()) {
            grouped.computeIfAbsent(message.namespace(), ignored -> new ArrayList<>()).add(message);
        }
        List<I18nNamespaceView> rows = new ArrayList<>();
        grouped.forEach((namespace, messages) -> {
            long complete = messages.stream()
                    .map(row -> catalog.published().getOrDefault(row.messageKey(), row))
                    .filter(I18nCopyQuality::isComplete).count();
            int coverage = messages.isEmpty() ? 0 : (int) Math.round(complete * 100.0D / messages.size());
            NamespaceMetadata metadata = configured.get(namespace);
            rows.add(new I18nNamespaceView(namespace, messages.size(), coverage,
                    metadata == null ? "-" : text(metadata.variants(), "-"),
                    metadata == null ? "-" : text(metadata.lastChange(), "-")));
        });
        return rows;
    }

    @Override
    public Optional<I18nMessagePairView> findMessagePair(String messageKey) {
        I18nMessageVersionEntity latest = latestVersion(messageKey, null);
        if (latest != null) return Optional.of(toVersionPair(latest));
        List<I18nMessageEntity> rows = messageRows(messageKey);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toPair(messageKey, rows, "v1", "published"));
    }

    @Override
    public Optional<I18nMessagePairView> findPublishedMessagePair(String messageKey) {
        List<I18nMessageEntity> rows = messageRows(messageKey).stream().filter(row -> Integer.valueOf(1).equals(row.getStatus())).toList();
        if (rows.isEmpty()) return Optional.empty();
        I18nMessageVersionEntity published = latestVersion(messageKey, "PUBLISHED");
        return Optional.of(toPair(messageKey, rows, published == null ? "v1" : versionLabel(published.getVersionNo()), "published"));
    }

    @Override
    public Optional<I18nMessagePairView> findDraftMessagePair(String messageKey) {
        return Optional.ofNullable(latestVersion(messageKey, "DRAFT")).map(this::toVersionPair);
    }

    @Override
    public Optional<I18nMessagePairView> findMessagePairForUpdate(String messageKey) {
        I18nMessageVersionEntity latest = messageVersionMapper.selectOne(
                new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, messageKey.trim())
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                        .orderByDesc(I18nMessageVersionEntity::getVersionNo)
                        .last("LIMIT 1 FOR UPDATE"));
        return Optional.ofNullable(latest).map(this::toVersionPair);
    }

    @Override
    public Optional<I18nMessagePairView> findPublishedMessagePairForUpdate(String messageKey) {
        I18nMessageVersionEntity published = messageVersionMapper.selectOne(
                new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, messageKey.trim())
                        .eq(I18nMessageVersionEntity::getStatus, "PUBLISHED")
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                        .orderByDesc(I18nMessageVersionEntity::getVersionNo)
                        .last("LIMIT 1 FOR UPDATE"));
        if (published == null) return Optional.empty();
        List<I18nMessageEntity> rows = messageRows(messageKey).stream()
                .filter(row -> Integer.valueOf(1).equals(row.getStatus()))
                .toList();
        return rows.isEmpty()
                ? Optional.empty()
                : Optional.of(toPair(messageKey, rows, versionLabel(published.getVersionNo()), "published"));
    }

    @Override
    public List<I18nMessagePairView> listMessagePairs() {
        return new ArrayList<>(messageCatalog().current().values());
    }

    @Override
    public MessageCatalog messageCatalog() {
        Map<String, List<I18nMessageEntity>> copies = new LinkedHashMap<>();
        messageMapper.selectList(new LambdaQueryWrapper<I18nMessageEntity>()
                        .eq(I18nMessageEntity::getIsDeleted, 0).orderByAsc(I18nMessageEntity::getMessageKey)
                        .orderByAsc(I18nMessageEntity::getLocale))
                .forEach(row -> copies.computeIfAbsent(row.getMessageKey(), key -> new ArrayList<>()).add(row));
        Map<String, I18nMessageVersionEntity> latest = new LinkedHashMap<>();
        Map<String, String> publishedVersions = new LinkedHashMap<>();
        for (var version : messageVersionMapper.selectList(new LambdaQueryWrapper<I18nMessageVersionEntity>()
                .eq(I18nMessageVersionEntity::getIsDeleted, 0).orderByAsc(I18nMessageVersionEntity::getMessageKey)
                .orderByDesc(I18nMessageVersionEntity::getVersionNo))) {
            latest.putIfAbsent(version.getMessageKey(), version);
            if ("PUBLISHED".equalsIgnoreCase(version.getStatus())) {
                publishedVersions.putIfAbsent(version.getMessageKey(), versionLabel(version.getVersionNo()));
            }
        }
        Map<String, I18nMessagePairView> current = new LinkedHashMap<>();
        Map<String, I18nMessagePairView> published = new LinkedHashMap<>();
        // Preserve message-key order, followed by keys that exist only in the version table.
        copies.forEach((key, rows) -> {
            var version = latest.get(key);
            current.put(key, version == null ? toPair(key, rows, "v1", "published") : toVersionPair(version));
            var active = rows.stream().filter(row -> Integer.valueOf(1).equals(row.getStatus())).toList();
            if (!active.isEmpty()) {
                published.put(key, toPair(key, active, publishedVersions.getOrDefault(key, "v1"), "published"));
            }
        });
        latest.forEach((key, version) -> current.computeIfAbsent(key, ignored -> toVersionPair(version)));
        return new MessageCatalog(current, published);
    }

    @Override
    public List<I18nMessagePairView> listMessageVersions(String messageKey) {
        if (!StringUtils.hasText(messageKey)) return List.of();
        return messageVersionMapper.selectList(new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, messageKey.trim())
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                        .orderByDesc(I18nMessageVersionEntity::getVersionNo))
                .stream()
                .map(this::toVersionPair)
                .toList();
    }

    @Override
    public Optional<I18nMessagePairView> findMessageVersionForUpdate(String messageKey, String version) {
        if (!StringUtils.hasText(messageKey) || !StringUtils.hasText(version)
                || !version.trim().matches("(?i)^v[1-9][0-9]{0,8}$")) {
            return Optional.empty();
        }
        int versionNo = Integer.parseInt(version.trim().substring(1));
        return Optional.ofNullable(messageVersionMapper.selectOne(
                        new LambdaQueryWrapper<I18nMessageVersionEntity>()
                                .eq(I18nMessageVersionEntity::getMessageKey, messageKey.trim())
                                .eq(I18nMessageVersionEntity::getVersionNo, versionNo)
                                .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                                .last("LIMIT 1 FOR UPDATE")))
                .map(this::toVersionPair);
    }

    @Override
    public I18nMessagePairView saveMessagePair(String messageKey, String zh, String en, String vi, String status, LocalDateTime now) {
        return saveMessagePair(messageKey, zh, en, vi, null, status, now);
    }

    @Override
    public I18nMessagePairView saveMessagePair(String messageKey, String zh, String en, String vi,
            Map<String, String> translations, String status, LocalDateTime now) {
        String key = messageKey.trim();
        // Calls from older three-language editors preserve the other language values.
        if (translations == null) translations = findMessagePair(key)
                .map(I18nMessagePairView::translations).orElse(Map.of());
        if (!I18nCopyQuality.placeholdersMatch(en, translations))
            throw new ffdd.opsconsole.shared.exception.BizException(422, "I18N_PLACEHOLDERS_MISMATCH");
        boolean publish = "published".equalsIgnoreCase(status);
        I18nMessageVersionEntity version;
        if (!publish) {
            I18nMessageVersionEntity latest = latestVersion(key, null);
            I18nMessageVersionEntity previousDraft = latestVersion(key, "DRAFT");
            int nextVersionNo = latest == null ? 1 : value(latest.getVersionNo()) + 1;
            if (previousDraft != null) {
                if (messageVersionMapper.retireDraftCas(
                        key, value(previousDraft.getVersionNo()), now) != 1) {
                    // retireDraftCas is an optimistic CAS; zero rows means another writer
                    // changed the DRAFT between read and update, not an unknown DB result.
                    throw new BizException(409, "I18N_MESSAGE_VERSION_CONFLICT");
                }
                previousDraft.setIsDeleted(1);
                previousDraft.setUpdatedAt(now);
            }
            version = new I18nMessageVersionEntity();
            version.setMessageKey(key);
            version.setVersionNo(nextVersionNo);
            version.setCreatedAt(now);
            version.setIsDeleted(0);
        } else {
            version = latestVersion(key, "DRAFT");
            if (version != null && draftHoldsOtherText(version, zh, en, vi, translations)) {
                // An unpublished draft holding different text is someone's work in progress. A publish
                // coming from another source (an I1 copy publish, a template save) must be told instead of
                // silently replacing it: the draft is left as it is and the caller rejects with a conflict.
                throw new BizException(409, "I18N_DRAFT_OVERWRITE_CONFLICT");
            }
            if (version == null) {
                I18nMessageVersionEntity latest = latestVersion(key, null);
                version = new I18nMessageVersionEntity();
                version.setMessageKey(key);
                version.setVersionNo(latest == null ? 1 : value(latest.getVersionNo()) + 1);
                version.setCreatedAt(now);
                version.setIsDeleted(0);
            }
        }
        version.setTranslationsJson(MessageTranslations.json(translations));
        version.setZhValue(zh.trim()); version.setEnValue(en.trim()); version.setViValue(vi.trim());
        version.setStatus(publish ? "PUBLISHED" : "DRAFT"); version.setUpdatedAt(now);
        if (publish) {
            messageVersionMapper.selectList(new LambdaQueryWrapper<I18nMessageVersionEntity>()
                            .eq(I18nMessageVersionEntity::getMessageKey, key).eq(I18nMessageVersionEntity::getStatus, "PUBLISHED")
                            .eq(I18nMessageVersionEntity::getIsDeleted, 0)).forEach(previous -> {
                previous.setStatus("ARCHIVED"); previous.setUpdatedAt(now); messageVersionMapper.updateById(previous);
            });
        }
        if (version.getId() == null) messageVersionMapper.insert(version); else messageVersionMapper.updateById(version);
        if (publish) {
            upsertMessage(key, "zh-CN", zh, 1, now); upsertMessage(key, "en-US", en, 1, now); upsertMessage(key, "vi-VN", vi, 1, now);
            publishTranslations(key, translations, now);
        }
        return toVersionPair(version);
    }

    /** True when the stored draft's text differs from what this publish would write. */
    private boolean draftHoldsOtherText(I18nMessageVersionEntity draft, String zh, String en, String vi,
                                        Map<String, String> translations) {
        return !java.util.Objects.equals(draft.getZhValue(), zh.trim())
                || !java.util.Objects.equals(draft.getEnValue(), en.trim())
                || !java.util.Objects.equals(draft.getViValue(), vi.trim())
                || !MessageTranslations.read(draft.getTranslationsJson())
                        .equals(MessageTranslations.read(MessageTranslations.json(translations)));
    }

    @Override
    public I18nMessagePairView saveMessageDraftCas(
            String messageKey,
            String zh,
            String en,
            String vi,
            String expectedVersion,
            LocalDateTime now) {
        return saveMessageDraftCas(messageKey, zh, en, vi, null, expectedVersion, now);
    }

    @Override
    public I18nMessagePairView saveMessageDraftCas(String messageKey, String zh, String en, String vi,
            Map<String, String> translations, String expectedVersion, LocalDateTime now) {
        String key = messageKey.trim();
        String expected = expectedVersion == null ? "" : expectedVersion.trim().toLowerCase(Locale.ROOT);
        if (expected.isEmpty()) {
            I18nMessageVersionEntity initial = new I18nMessageVersionEntity();
            initial.setMessageKey(key);
            initial.setVersionNo(1);
            initial.setZhValue(zh.trim());
            initial.setEnValue(en.trim());
            initial.setViValue(vi.trim());
            initial.setTranslationsJson(MessageTranslations.json(translations));
            initial.setStatus("DRAFT");
            initial.setCreatedAt(now);
            initial.setUpdatedAt(now);
            initial.setIsDeleted(0);
            try {
                messageVersionMapper.insert(initial);
            } catch (DuplicateKeyException ex) {
                throw versionConflict(ex);
            }
            return toVersionPair(initial);
        }
        if (!expected.matches("^v[1-9][0-9]{0,8}$")) {
            throw versionConflict(null);
        }

        int expectedVersionNo = Integer.parseInt(expected.substring(1));
        int nextVersionNo = Math.addExact(expectedVersionNo, 1);
        I18nMessageVersionEntity expectedRow = latestVersion(key, null);
        if (expectedRow == null || value(expectedRow.getVersionNo()) != expectedVersionNo) {
            throw versionConflict(null);
        }

        String translationsJson = translations == null
                ? expectedRow.getTranslationsJson() : MessageTranslations.json(translations);
        if ("DRAFT".equalsIgnoreCase(expectedRow.getStatus())) {
            if (messageVersionMapper.retireDraftCas(key, expectedVersionNo, now) != 1) {
                throw versionConflict(null);
            }
            I18nMessageVersionEntity saved = draftVersion(
                    key, nextVersionNo, zh, en, vi, translationsJson, now);
            // Once the current DRAFT row is retired atomically, this transaction is
            // the sole writer allowed to allocate the next version. An unexpected
            // insert failure must escape so Spring rolls the retirement back.
            messageVersionMapper.insert(saved);
            return toVersionPair(saved);
        }

        try {
            if (messageVersionMapper.insertLocalizedDraftCas(
                    key,
                    expectedVersionNo,
                    nextVersionNo,
                    zh.trim(),
                    en.trim(),
                    vi.trim(),
                    translationsJson,
                    now) != 1) {
                throw versionConflict(null);
            }
        } catch (DuplicateKeyException ex) {
            throw versionConflict(ex);
        }
        return toVersionPair(draftVersion(key, nextVersionNo, zh, en, vi, translationsJson, now));
    }

    @Override
    public I18nMessagePairView archiveMessage(String messageKey, LocalDateTime now) {
        String key = messageKey.trim();
        messageRows(key).forEach(row -> { row.setStatus(0); row.setUpdatedAt(now); messageMapper.updateById(row); });
        I18nMessageVersionEntity published = latestVersion(key, "PUBLISHED");
        if (published == null) throw new IllegalArgumentException(key);
        published.setStatus("ARCHIVED"); published.setUpdatedAt(now); messageVersionMapper.updateById(published);
        return toVersionPair(published);
    }

    @Override
    public I18nMessagePairView restoreMessageVersion(
            String messageKey,
            String targetVersion,
            String expectedCurrentVersion,
            LocalDateTime now) {
        String key = messageKey.trim();
        I18nMessageVersionEntity current = messageVersionMapper.selectOne(
                new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, key)
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                        .orderByDesc(I18nMessageVersionEntity::getVersionNo)
                        .last("LIMIT 1 FOR UPDATE"));
        if (current == null || !versionLabel(current.getVersionNo()).equals(expectedCurrentVersion)) {
            throw new IllegalStateException("I18N_MESSAGE_VERSION_CONFLICT");
        }
        I18nMessageVersionEntity target = messageVersionMapper.selectOne(
                new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, key)
                        .eq(I18nMessageVersionEntity::getVersionNo, Integer.parseInt(targetVersion.substring(1)))
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                        .last("LIMIT 1 FOR UPDATE"));
        if (target == null || !"ARCHIVED".equalsIgnoreCase(target.getStatus())) {
            throw new IllegalStateException("I18N_ROLLBACK_TARGET_INVALID");
        }
        messageVersionMapper.selectList(new LambdaQueryWrapper<I18nMessageVersionEntity>()
                        .eq(I18nMessageVersionEntity::getMessageKey, key)
                        .eq(I18nMessageVersionEntity::getStatus, "PUBLISHED")
                        .eq(I18nMessageVersionEntity::getIsDeleted, 0))
                .forEach(previous -> {
                    previous.setStatus("ARCHIVED");
                    previous.setUpdatedAt(now);
                    messageVersionMapper.updateById(previous);
                });
        I18nMessageVersionEntity restored = new I18nMessageVersionEntity();
        restored.setMessageKey(key);
        restored.setVersionNo(value(current.getVersionNo()) + 1);
        restored.setZhValue(target.getZhValue());
        restored.setEnValue(target.getEnValue());
        restored.setViValue(target.getViValue());
        restored.setTranslationsJson(target.getTranslationsJson());
        restored.setStatus("PUBLISHED");
        restored.setCreatedAt(now);
        restored.setUpdatedAt(now);
        restored.setIsDeleted(0);
        messageVersionMapper.insert(restored);
        upsertMessage(key, "zh-CN", restored.getZhValue(), 1, now);
        upsertMessage(key, "en-US", restored.getEnValue(), 1, now);
        upsertMessage(key, "vi-VN", restored.getViValue(), 1, now);
        publishTranslations(key, MessageTranslations.read(restored.getTranslationsJson()), now);
        return toVersionPair(restored);
    }

    @Override
    public List<I18nIntegrityIssueView> listIntegrityIssues() {
        return integrityIssueMapper.selectList(new LambdaQueryWrapper<I18nIntegrityIssueEntity>()
                        .eq(I18nIntegrityIssueEntity::getIsDeleted, 0)
                        .orderByAsc(I18nIntegrityIssueEntity::getSortOrder)
                        .orderByAsc(I18nIntegrityIssueEntity::getIssueCode))
                .stream()
                .map(this::toIssue)
                .toList();
    }

    @Override
    public I18nIntegrityIssueView markIssueFixed(String issueCode, LocalDateTime now) {
        I18nIntegrityIssueEntity entity = integrityIssueMapper.selectOne(new LambdaQueryWrapper<I18nIntegrityIssueEntity>()
                .eq(I18nIntegrityIssueEntity::getIssueCode, issueCode)
                .eq(I18nIntegrityIssueEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        if (entity == null) {
            throw new IllegalArgumentException(issueCode);
        }
        entity.setStatus("fixed");
        entity.setUpdatedAt(now);
        integrityIssueMapper.updateById(entity);
        return toIssue(entity);
    }

    @Override
    public List<I18nHardcodedFindingView> listHardcodedFindings() {
        return hardcodedFindingMapper.selectList(new LambdaQueryWrapper<I18nHardcodedFindingEntity>()
                        .eq(I18nHardcodedFindingEntity::getIsDeleted, 0)
                        .orderByAsc(I18nHardcodedFindingEntity::getSortOrder)
                        .orderByAsc(I18nHardcodedFindingEntity::getLocation))
                .stream()
                .map(row -> new I18nHardcodedFindingView(
                        row.getLocation(),
                        row.getRawCopy(),
                        row.getSuggestedKey(),
                        normalizedStatus(row.getStatus())))
                .toList();
    }

    @Override
    public List<CourseRewardEntry> lockedCourseRewards() {
        Map<List<String>, CourseRewardEntry> rewards = new LinkedHashMap<>();
        for (var row : helpArticleMapper.currentCourseRewards()) {
            String id = courseId(row.getArticleCode());
            String version = "v" + Math.max(1, value(row.getVersionNo()));
            rewards.put(List.of(id, version), new CourseRewardEntry(id, row.getTitle(), version, row.getRewardNex()));
        }
        for (var row : courseVersionMapper.currentDraftRewards()) {
            var draft = toCourseVersionView(row);
            var entry = new CourseRewardEntry(draft.courseId(), draft.payload().titleZh(), draft.version(), draft.payload().rewardNex());
            var key = List.of(draft.courseId(), draft.version());
            var current = rewards.get(key);
            if (current == null || current.rewardNex() == null || entry.rewardNex() == null
                    || current.rewardNex().compareTo(entry.rewardNex()) != 0) {
                if (current != null) rewards.put(List.of(draft.courseId(), draft.version(), "draft"), entry);
                else rewards.put(key, entry);
            }
        }
        return List.copyOf(rewards.values());
    }

    @Override
    public List<LearningCourseView> listCourses(MessageCatalog catalog) {
        return learningCourseEntities().stream().map(entity -> {
            String prefix = "learn." + courseId(entity.getArticleCode());
            return toCourseView(entity, catalog.current().get(prefix + ".title"), catalog.current().get(prefix + ".body"));
        }).toList();
    }

    @Override
    public List<LearningCourseView> listCourses() {
        return learningCourseEntities().stream()
                .map(this::toCourseView)
                .toList();
    }

    @Override
    public Optional<LearningCourseView> findCourse(String courseId) {
        return findCourseEntity(courseId).map(this::toCourseView);
    }

    @Override
    public Optional<LearningCourseView> findCourseForUpdate(String courseId) {
        return Optional.ofNullable(helpArticleMapper.lockLearningCourse(courseId)).map(this::toCourseView);
    }

    @Override
    public Optional<LearningCourseView> findLegacyCourseDraftForActivation(String courseId) {
        return Optional.ofNullable(helpArticleMapper.lockLearningCourse(courseId))
                .map(entity -> {
                    String key = "learn." + courseId(entity.getArticleCode());
                    return toCourseView(entity, lockCourseCopy(key + ".title"), lockCourseCopy(key + ".body"));
                });
    }

    private I18nMessagePairView lockCourseCopy(String key) {
        return findMessagePairForUpdate(key).orElseGet(() -> {
            var rows = messageMapper.selectList(new LambdaQueryWrapper<I18nMessageEntity>()
                    .eq(I18nMessageEntity::getMessageKey, key)
                    .eq(I18nMessageEntity::getIsDeleted, 0)
                    .last("FOR UPDATE"));
            return rows.isEmpty() ? null : toPair(key, rows, "v1", "published");
        });
    }

    @Override
    public List<LearningCourseView> listPublishedCourses() {
        return learningCourseEntities().stream()
                .filter(entity -> Integer.valueOf(1).equals(entity.getStatus()))
                .map(entity -> toCourseView(entity, true)).toList();
    }

    @Override
    public Optional<LearningCourseView> findPublishedCourse(String courseId) {
        return findCourseEntity(courseId)
                .filter(entity -> Integer.valueOf(1).equals(entity.getStatus()))
                .map(entity -> toCourseView(entity, true));
    }

    @Override
    public Optional<LearningCourseView> findPublishedCourseForUpdate(String courseId) {
        return Optional.ofNullable(helpArticleMapper.lockLearningCourse(courseId))
                .filter(entity -> Integer.valueOf(1).equals(entity.getStatus()))
                .map(entity -> toCourseView(entity, true));
    }

    @Override
    public LearningCourseView createCourse(String courseId, LearningCourseUpsertRequest request, LocalDateTime now) {
        HelpArticleEntity entity = new HelpArticleEntity();
        String category = request.category().trim().toLowerCase(Locale.ROOT);
        entity.setArticleCode("learn." + category + "." + courseId);
        entity.setTitle(request.titleZh().trim());
        entity.setContent(request.bodyZh().trim());
        entity.setCategory(category);
        entity.setLevel(request.difficulty().trim().toLowerCase(Locale.ROOT));
        entity.setFormat(toDbFormat(request.format()));
        entity.setSurface("learn");
        entity.setDurationMin(parseDuration(request.duration()));
        entity.setRewardNex(request.rewardNex());
        entity.setProgressPct(0);
        entity.setFeatured(0);
        entity.setEmoji(icon(category));
        entity.setTint(tint(category));
        entity.setSortOrder(nextLearningSortOrder());
        entity.setStatus(0);
        applyQuiz(entity, request);
        entity.setVersionNo(1);
        entity.setRevision(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        helpArticleMapper.insert(entity);
        saveMessagePair("learn." + courseId + ".title", request.titleZh().trim(), request.titleEn().trim(), request.titleVi().trim(), request.titleTranslations(), "draft", now);
        saveMessagePair("learn." + courseId + ".body", request.bodyZh().trim(), request.bodyEn().trim(), request.bodyVi().trim(), request.bodyTranslations(), "draft", now);
        return findCourse(courseId).orElseGet(() -> toCourseView(entity));
    }

    @Override
    public List<I18nIntegrityIssueView> recomputeIntegrity(LocalDateTime now) {
        return recomputeIntegrity(now, List.of("en"));
    }

    @Override
    public List<I18nIntegrityIssueView> recomputeIntegrity(LocalDateTime now, List<String> requiredLanguages) {
        Map<String, List<String>> samples = new LinkedHashMap<>();
        for (String code : List.of("missing-zh", "missing-en", "missing-vi", "placeholder",
                "placeholder-text", "retired-brand")) {
            samples.put(code, new ArrayList<>());
        }
        for (I18nMessagePairView current : listMessagePairs()) {
            // A newer draft must not hide invalid copy that is still published to App users.
            I18nMessagePairView message = findPublishedMessagePair(current.messageKey()).orElse(current);
            for (String code : I18nCopyQuality.integrityIssueCodes(message, requiredLanguages)) {
                samples.get(code).add(message.messageKey());
            }
        }
        upsertIntegrity("missing-zh", "缺少中文镜像", samples.get("missing-zh"), 10, now);
        upsertIntegrity("missing-en", "缺少英文镜像", samples.get("missing-en"), 20, now);
        upsertIntegrity("missing-vi", "缺少越南语镜像", samples.get("missing-vi"), 30, now);
        upsertIntegrity("placeholder", "占位符不一致", samples.get("placeholder"), 40, now);
        upsertIntegrity("placeholder-text", "占位文本未替换", samples.get("placeholder-text"), 50, now);
        upsertIntegrity("retired-brand", "仍使用退役品牌", samples.get("retired-brand"), 60, now);
        return listIntegrityIssues();
    }

    @Override
    public LearningCourseView updateCourseDraft(String courseId, LearningCourseUpsertRequest request, LocalDateTime now) {
        HelpArticleEntity entity = findCourseEntity(courseId).orElseThrow();
        String category = request.category().trim().toLowerCase(Locale.ROOT);
        entity.setArticleCode("learn." + category + "." + courseId);
        entity.setTitle(request.titleZh().trim());
        entity.setContent(request.bodyZh().trim());
        entity.setCategory(category);
        entity.setLevel(request.difficulty().trim().toLowerCase(Locale.ROOT));
        entity.setFormat(toDbFormat(request.format()));
        entity.setDurationMin(parseDuration(request.duration()));
        entity.setRewardNex(request.rewardNex());
        entity.setEmoji(icon(category));
        entity.setTint(tint(category));
        applyQuiz(entity, request);
        entity.setRevision(longValue(entity.getRevision()) + 1L);
        entity.setUpdatedAt(now);
        long expectedRevision = request.expectedRevision() == null
                ? longValue(entity.getRevision()) - 1L
                : request.expectedRevision();
        int affected = helpArticleMapper.update(entity, Wrappers.<HelpArticleEntity>lambdaUpdate()
                .eq(HelpArticleEntity::getId, entity.getId())
                .eq(HelpArticleEntity::getRevision, expectedRevision)
                .eq(HelpArticleEntity::getIsDeleted, 0));
        if (affected != 1) {
            throw new IllegalStateException("LEARNING_COURSE_REVISION_CONFLICT");
        }
        saveMessagePair("learn." + courseId + ".title", request.titleZh().trim(), request.titleEn().trim(), request.titleVi().trim(), request.titleTranslations(), "draft", now);
        saveMessagePair("learn." + courseId + ".body", request.bodyZh().trim(), request.bodyEn().trim(), request.bodyVi().trim(), request.bodyTranslations(), "draft", now);
        return findCourse(courseId).orElseGet(() -> toCourseView(entity));
    }

    @Override
    public void deleteCourseDraft(String courseId, LocalDateTime now) {
        HelpArticleEntity entity = findCourseEntity(courseId).orElseThrow();
        entity.setIsDeleted(1);
        entity.setRevision(longValue(entity.getRevision()) + 1L);
        entity.setUpdatedAt(now);
        helpArticleMapper.updateById(entity);
    }

    @Override
    public LearningCourseView updateCourseStatus(String courseId, String status, LocalDateTime now) {
        HelpArticleEntity entity = Optional.ofNullable(helpArticleMapper.lockLearningCourse(courseId)).orElseThrow();
        entity.setStatus(toDbCourseStatus(status));
        entity.setRevision(longValue(entity.getRevision()) + 1L);
        entity.setUpdatedAt(now);
        helpArticleMapper.updateById(entity);
        return toCourseView(entity);
    }

    @Override
    public LearningCourseView publishLegacyCourseDraft(LearningCourseView course, LocalDateTime now) {
        String key = "learn." + course.id();
        saveMessagePair(key + ".title", course.titleZh(), course.titleEn(), course.titleVi(), course.titleTranslations(), "published", now);
        saveMessagePair(key + ".body", course.bodyZh(), course.bodyEn(), course.bodyVi(), course.bodyTranslations(), "published", now);
        return updateCourseStatus(course.id(), "published", now);
    }

    @Override
    public LearningCourseView updateCourseReward(String courseId, BigDecimal rewardNex, LocalDateTime now) {
        HelpArticleEntity entity = Optional.ofNullable(helpArticleMapper.lockLearningCourse(courseId)).orElseThrow();
        entity.setRewardNex(rewardNex);
        entity.setRevision(longValue(entity.getRevision()) + 1L);
        entity.setUpdatedAt(now);
        helpArticleMapper.updateById(entity);
        return toCourseView(entity);
    }

    @Override
    public LearningCourseView updateFeaturedCourse(String courseId, LocalDateTime now) {
        HelpArticleEntity target = findCourseEntity(courseId).orElseThrow();
        helpArticleMapper.selectSingleFeaturedLearningCourse(target.getArticleCode(), now);
        return findCourse(courseId).orElseThrow();
    }

    @Override
    public List<LearningCourseVersionView> listCourseVersions(String courseId) {
        return courseVersionMapper.selectList(new LambdaQueryWrapper<LearningCourseVersionEntity>()
                        .eq(LearningCourseVersionEntity::getCourseId, courseId)
                        .eq(LearningCourseVersionEntity::getIsDeleted, 0)
                        .orderByDesc(LearningCourseVersionEntity::getCreatedAt))
                .stream().map(this::toCourseVersionView).toList();
    }

    @Override
    public List<String> listAllCourseVersionLabels(String courseId) {
        return courseVersionMapper.listAllVersionLabels(courseId);
    }

    @Override
    public Optional<LearningCourseVersionView> findCourseVersion(String courseId, String version) {
        return Optional.ofNullable(courseVersionMapper.selectOne(new LambdaQueryWrapper<LearningCourseVersionEntity>()
                        .eq(LearningCourseVersionEntity::getCourseId, courseId)
                        .eq(LearningCourseVersionEntity::getVersionLabel, version)
                        .eq(LearningCourseVersionEntity::getIsDeleted, 0)
                        .last("LIMIT 1")))
                .map(this::toCourseVersionView);
    }

    @Override
    public Optional<LearningCourseVersionView> findCourseVersionForActivation(String courseId, String version) {
        return courseVersionMapper.lockCourseVersions(courseId).stream()
                .filter(row -> version == null ? "DRAFT".equals(row.getStatus()) : version.equals(row.getVersionLabel()))
                .findFirst()
                .map(this::toCourseVersionView);
    }

    @Override
    public LearningCourseVersionView saveCourseVersion(String courseId, String version, String status,
            LearningCourseUpsertRequest request, Long expectedRevision, LocalDateTime now) {
        List<LearningCourseVersionEntity> lockedVersions = courseVersionMapper.lockCourseVersions(courseId);
        LearningCourseVersionEntity entity = courseVersionMapper.selectOne(new LambdaQueryWrapper<LearningCourseVersionEntity>()
                .eq(LearningCourseVersionEntity::getCourseId, courseId)
                .eq(LearningCourseVersionEntity::getVersionLabel, version)
                .eq(LearningCourseVersionEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        String payload;
        try {
            payload = JSON.writeValueAsString(request);
        } catch (Exception ex) {
            throw new IllegalArgumentException("LEARNING_COURSE_VERSION_SERIALIZATION_FAILED", ex);
        }
        if (entity == null) {
            if (lockedVersions.stream().anyMatch(row -> "DRAFT".equals(row.getStatus()))) {
                throw new IllegalStateException("LEARNING_COURSE_DRAFT_VERSION_ALREADY_EXISTS");
            }
            entity = new LearningCourseVersionEntity();
            entity.setCourseId(courseId);
            entity.setVersionLabel(version);
            entity.setStatus(status);
            entity.setPayloadJson(payload);
            entity.setRevision(0L);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            entity.setIsDeleted(0);
            courseVersionMapper.insert(entity);
        } else {
            if (!"DRAFT".equals(entity.getStatus()) || expectedRevision == null || expectedRevision.longValue() != longValue(entity.getRevision())) {
                throw new IllegalStateException("LEARNING_COURSE_VERSION_REVISION_CONFLICT");
            }
            long revision = longValue(entity.getRevision());
            entity.setPayloadJson(payload);
            entity.setRevision(revision + 1L);
            entity.setUpdatedAt(now);
            int affected = courseVersionMapper.update(entity, Wrappers.<LearningCourseVersionEntity>lambdaUpdate()
                    .eq(LearningCourseVersionEntity::getId, entity.getId())
                    .eq(LearningCourseVersionEntity::getRevision, revision)
                    .eq(LearningCourseVersionEntity::getStatus, "DRAFT")
                    .eq(LearningCourseVersionEntity::getIsDeleted, 0));
            if (affected != 1) throw new IllegalStateException("LEARNING_COURSE_VERSION_REVISION_CONFLICT");
        }
        return toCourseVersionView(entity);
    }

    @Override
    public void deleteCourseVersion(String courseId, String version, LocalDateTime now) {
        LearningCourseVersionEntity entity = courseVersionMapper.selectOne(new LambdaQueryWrapper<LearningCourseVersionEntity>()
                .eq(LearningCourseVersionEntity::getCourseId, courseId)
                .eq(LearningCourseVersionEntity::getVersionLabel, version)
                .eq(LearningCourseVersionEntity::getStatus, "DRAFT")
                .eq(LearningCourseVersionEntity::getIsDeleted, 0).last("LIMIT 1"));
        if (entity == null) throw new BizException(409, "LEARNING_COURSE_VERSION_NOT_DRAFT");
        int affected = courseVersionMapper.update(null, Wrappers.<LearningCourseVersionEntity>lambdaUpdate()
                .set(LearningCourseVersionEntity::getIsDeleted, 1)
                .set(LearningCourseVersionEntity::getUpdatedAt, now)
                .eq(LearningCourseVersionEntity::getId, entity.getId())
                .eq(LearningCourseVersionEntity::getStatus, "DRAFT")
                .eq(LearningCourseVersionEntity::getIsDeleted, 0));
        if (affected != 1) throw new BizException(409, "LEARNING_COURSE_VERSION_NOT_DRAFT");
    }

    @Override
    public LearningCourseView activateCourseVersion(String courseId, String version, String expectedStatus,
            String expectedCurrentVersion, long expectedCurrentRevision, LocalDateTime now) {
        // Keep the lock order aligned with draft updates: course row first, version rows second.
        HelpArticleEntity entity = helpArticleMapper.lockLearningCourse(courseId);
        if (entity == null) throw new IllegalStateException("LEARNING_COURSE_NOT_FOUND");
        if (!versionLabel(entity.getVersionNo()).equals(expectedCurrentVersion)) {
            throw new IllegalStateException("LEARNING_COURSE_CURRENT_VERSION_CONFLICT");
        }
        if (longValue(entity.getRevision()) != expectedCurrentRevision) {
            throw new IllegalStateException("LEARNING_COURSE_CURRENT_REVISION_CONFLICT");
        }
        List<LearningCourseVersionEntity> versions = courseVersionMapper.lockCourseVersions(courseId);
        LearningCourseVersionEntity selected = versions.stream()
                .filter(row -> version.equals(row.getVersionLabel()))
                .findFirst().orElse(null);
        if (selected == null) throw new IllegalStateException("LEARNING_COURSE_VERSION_NOT_FOUND");
        if (!expectedStatus.equals(selected.getStatus())) {
            throw new IllegalStateException("LEARNING_COURSE_VERSION_STATE_CONFLICT");
        }
        LearningCourseUpsertRequest request = readCourseVersionPayload(selected.getPayloadJson());
        String titleError = I18nCopyQuality.publishError(request.titleZh(), request.titleEn(), request.titleVi());
        String bodyError = I18nCopyQuality.publishError(request.bodyZh(), request.bodyEn(), request.bodyVi());
        if (titleError != null || bodyError != null) {
            throw new BizException(422, titleError != null ? titleError : bodyError);
        }
        String category = request.category().trim().toLowerCase(Locale.ROOT);
        entity.setArticleCode("learn." + category + "." + courseId);
        entity.setTitle(request.titleZh().trim());
        entity.setContent(request.bodyZh().trim());
        entity.setCategory(category);
        entity.setLevel(request.difficulty().trim().toLowerCase(Locale.ROOT));
        entity.setFormat(toDbFormat(request.format()));
        entity.setDurationMin(parseDuration(request.duration()));
        entity.setRewardNex(request.rewardNex());
        entity.setEmoji(icon(category));
        entity.setTint(tint(category));
        entity.setStatus(1);
        entity.setVersionNo(parseVersion(version));
        applyQuiz(entity, request);
        entity.setRevision(longValue(entity.getRevision()) + 1L);
        entity.setUpdatedAt(now);
        helpArticleMapper.updateById(entity);
        for (LearningCourseVersionEntity row : versions) {
            String nextStatus = row.getId().equals(selected.getId()) ? "PUBLISHED"
                    : "PUBLISHED".equals(row.getStatus()) ? "SUPERSEDED" : row.getStatus();
            if (!nextStatus.equals(row.getStatus())) {
                row.setStatus(nextStatus);
                row.setUpdatedAt(now);
                courseVersionMapper.updateById(row);
            }
        }
        saveMessagePair("learn." + courseId + ".title", request.titleZh().trim(), request.titleEn().trim(), request.titleVi().trim(), MessageTranslations.clean(request.titleTranslations()), "published", now);
        saveMessagePair("learn." + courseId + ".body", request.bodyZh().trim(), request.bodyEn().trim(), request.bodyVi().trim(), MessageTranslations.clean(request.bodyTranslations()), "published", now);
        return findCourse(courseId).orElseGet(() -> toCourseView(entity));
    }

    private LearningCourseVersionView toCourseVersionView(LearningCourseVersionEntity entity) {
        return new LearningCourseVersionView(entity.getCourseId(), entity.getVersionLabel(), entity.getStatus(),
                readCourseVersionPayload(entity.getPayloadJson()), longValue(entity.getRevision()), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private LearningCourseUpsertRequest readCourseVersionPayload(String payload) {
        try {
            return JSON.readValue(payload, LearningCourseUpsertRequest.class);
        } catch (Exception ex) {
            throw new IllegalArgumentException("LEARNING_COURSE_VERSION_DESERIALIZATION_FAILED", ex);
        }
    }

    private int parseVersion(String version) {
        try { return Integer.parseInt(version.substring(1)); }
        catch (Exception ex) { throw new IllegalArgumentException("LEARNING_COURSE_VERSION_INVALID", ex); }
    }

    @Override
    public BigDecimal weeklyGrantedLearningReward() {
        BigDecimal value = appLearningMapper.sumGrantedRewardThisWeek();
        return value == null ? BigDecimal.ZERO : value;
    }

    @Override
    public Map<String, String> listPublishedMessages(String namespace, String locale) {
        LambdaQueryWrapper<I18nMessageEntity> query = new LambdaQueryWrapper<I18nMessageEntity>()
                .eq(I18nMessageEntity::getLocale, locale)
                .eq(I18nMessageEntity::getStatus, 1)
                .eq(I18nMessageEntity::getIsDeleted, 0)
                .orderByAsc(I18nMessageEntity::getMessageKey);
        if (StringUtils.hasText(namespace)) {
            query.likeRight(I18nMessageEntity::getMessageKey, namespace.trim() + ".");
        }
        Map<String, String> result = new LinkedHashMap<>();
        messageMapper.selectList(query).forEach(row -> result.put(row.getMessageKey(), row.getMessageValue()));
        return result;
    }

    private List<I18nMessageEntity> messageRows(String messageKey) {
        return messageMapper.selectList(new LambdaQueryWrapper<I18nMessageEntity>()
                .eq(I18nMessageEntity::getMessageKey, messageKey)
                .eq(I18nMessageEntity::getIsDeleted, 0));
    }

    private void ensureNamespace(NamespaceSeed seed, LocalDateTime now) {
        I18nNamespaceEntity existing = namespaceMapper.selectOne(new LambdaQueryWrapper<I18nNamespaceEntity>()
                .eq(I18nNamespaceEntity::getNamespaceCode, seed.code())
                .eq(I18nNamespaceEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        I18nNamespaceEntity entity = new I18nNamespaceEntity();
        entity.setNamespaceCode(seed.code());
        entity.setKeyCount(seed.keys());
        entity.setCoveragePct(seed.coverage());
        entity.setVariants(seed.variants());
        entity.setLastChange(seed.lastChange());
        entity.setStatus(1);
        entity.setSortOrder(seed.sortOrder());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        namespaceMapper.insert(entity);
    }

    private void ensureIssue(IssueSeed seed, LocalDateTime now) {
        I18nIntegrityIssueEntity existing = integrityIssueMapper.selectOne(new LambdaQueryWrapper<I18nIntegrityIssueEntity>()
                .eq(I18nIntegrityIssueEntity::getIssueCode, seed.code())
                .eq(I18nIntegrityIssueEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        I18nIntegrityIssueEntity entity = new I18nIntegrityIssueEntity();
        entity.setIssueCode(seed.code());
        entity.setIssueKind(seed.kind());
        entity.setIssueCount(seed.count());
        entity.setSamplesText(seed.samples());
        entity.setStatus("open");
        entity.setSortOrder(seed.sortOrder());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        integrityIssueMapper.insert(entity);
    }

    private void ensureFinding(FindingSeed seed, LocalDateTime now) {
        I18nHardcodedFindingEntity existing = hardcodedFindingMapper.selectOne(new LambdaQueryWrapper<I18nHardcodedFindingEntity>()
                .eq(I18nHardcodedFindingEntity::getLocation, seed.location())
                .eq(I18nHardcodedFindingEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        I18nHardcodedFindingEntity entity = new I18nHardcodedFindingEntity();
        entity.setLocation(seed.location());
        entity.setRawCopy(seed.rawCopy());
        entity.setSuggestedKey(seed.suggestedKey());
        entity.setStatus("open");
        entity.setSortOrder(seed.sortOrder());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        hardcodedFindingMapper.insert(entity);
    }

    private void ensureCourse(CourseSeed seed, LocalDateTime now) {
        if (findCourseEntity(seed.id()).isPresent()) {
            return;
        }
        HelpArticleEntity entity = new HelpArticleEntity();
        String category = seed.category().toLowerCase(Locale.ROOT);
        entity.setArticleCode("learn." + category + "." + seed.id());
        entity.setTitle(seed.titleZh());
        entity.setContent(seed.titleZh() + " 课程正文");
        entity.setCategory(category);
        entity.setLevel(seed.level().toLowerCase(Locale.ROOT));
        entity.setFormat(toDbFormat(seed.format()));
        entity.setSurface("learn");
        entity.setDurationMin(parseDuration(seed.duration()));
        entity.setRewardNex(new BigDecimal(seed.rewardNex()));
        entity.setProgressPct(0);
        entity.setFeatured(seed.featured() ? 1 : 0);
        entity.setEmoji(icon(category));
        entity.setTint(tint(category));
        entity.setSortOrder(seed.sortOrder());
        entity.setStatus(1);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setIsDeleted(0);
        helpArticleMapper.insert(entity);
        saveMessagePair("learn." + seed.id() + ".title", seed.titleZh(), seed.titleEn(), "published", now);
        saveMessagePair("learn." + seed.id() + ".body", seed.titleZh() + " 课程正文", seed.titleEn() + " course body.", "published", now);
    }

    private void upsertMessage(String messageKey, String locale, String value, int status, LocalDateTime now) {
        I18nMessageEntity entity = messageMapper.selectOne(new LambdaQueryWrapper<I18nMessageEntity>()
                .eq(I18nMessageEntity::getMessageKey, messageKey)
                .eq(I18nMessageEntity::getLocale, locale)
                .eq(I18nMessageEntity::getIsDeleted, 0)
                .last("LIMIT 1"));
        if (entity == null) {
            entity = new I18nMessageEntity();
            entity.setMessageKey(messageKey);
            entity.setLocale(locale);
            entity.setCreatedAt(now);
            entity.setIsDeleted(0);
        }
        entity.setMessageValue(value);
        entity.setStatus(status);
        entity.setUpdatedAt(now);
        if (entity.getId() == null) {
            messageMapper.insert(entity);
        } else {
            messageMapper.updateById(entity);
        }
    }

    private void publishTranslations(String key, Map<String, String> translations, LocalDateTime now) {
        // Remove translations omitted by this revision, including when rolling back to a legacy version.
        messageMapper.update(null, Wrappers.<I18nMessageEntity>lambdaUpdate()
                .eq(I18nMessageEntity::getMessageKey, key)
                .eq(I18nMessageEntity::getIsDeleted, 0)
                .in(I18nMessageEntity::getLocale, MessageTranslations.LOCALES.values())
                .set(I18nMessageEntity::getStatus, 0).set(I18nMessageEntity::getUpdatedAt, now));
        translations.forEach((code, value) -> upsertMessage(key, MessageTranslations.LOCALES.get(code), value, 1, now));
    }

    private I18nMessageVersionEntity latestVersion(String messageKey, String status) {
        return messageVersionMapper.selectOne(new LambdaQueryWrapper<I18nMessageVersionEntity>()
                .eq(I18nMessageVersionEntity::getMessageKey, messageKey.trim())
                .eq(StringUtils.hasText(status), I18nMessageVersionEntity::getStatus, status)
                .eq(I18nMessageVersionEntity::getIsDeleted, 0)
                .orderByDesc(I18nMessageVersionEntity::getVersionNo).last("LIMIT 1"));
    }

    private IllegalStateException versionConflict(Throwable cause) {
        return cause == null
                ? new IllegalStateException("I18N_MESSAGE_VERSION_CONFLICT")
                : new IllegalStateException("I18N_MESSAGE_VERSION_CONFLICT", cause);
    }

    private I18nMessageVersionEntity draftVersion(
            String messageKey,
            int versionNo,
            String zh,
            String en,
            String vi,
            String translationsJson,
            LocalDateTime now) {
        I18nMessageVersionEntity saved = new I18nMessageVersionEntity();
        saved.setMessageKey(messageKey);
        saved.setVersionNo(versionNo);
        saved.setZhValue(zh.trim());
        saved.setEnValue(en.trim());
        saved.setViValue(vi.trim());
        saved.setTranslationsJson(translationsJson);
        saved.setStatus("DRAFT");
        saved.setCreatedAt(now);
        saved.setUpdatedAt(now);
        saved.setIsDeleted(0);
        return saved;
    }

    private I18nMessagePairView toPair(String messageKey, List<I18nMessageEntity> rows, String version, String forcedStatus) {
        String en = "";
        String zh = "";
        String vi = "";
        Map<String, String> translations = new LinkedHashMap<>();
        int minStatus = 1;
        for (I18nMessageEntity row : rows) {
            if ("en-US".equalsIgnoreCase(row.getLocale())) {
                en = text(row.getMessageValue(), "");
            }
            if ("zh-CN".equalsIgnoreCase(row.getLocale())) {
                zh = text(row.getMessageValue(), "");
            }
            if ("vi-VN".equalsIgnoreCase(row.getLocale())) {
                vi = text(row.getMessageValue(), "");
            }
            if (MessageTranslations.LOCALES.containsValue(row.getLocale())) {
                if (Integer.valueOf(1).equals(row.getStatus())) translations.put(
                        row.getLocale().split("-")[0], row.getMessageValue());
                continue;
            }
            if (row.getStatus() == null || row.getStatus() == 0) {
                minStatus = 0;
            }
        }
        String status = StringUtils.hasText(forcedStatus) ? forcedStatus : (minStatus == 1 ? "published" : "draft");
        Set<String> placeholders = new TreeSet<>();
        placeholders.addAll(placeholders(en));
        placeholders.addAll(placeholders(zh));
        placeholders.addAll(placeholders(vi));
        return new I18nMessagePairView(messageKey, namespaceOf(messageKey), en, zh, vi, status, version, List.copyOf(placeholders), translations);
    }

    private I18nMessagePairView toVersionPair(I18nMessageVersionEntity entity) {
        String zh = text(entity.getZhValue(), ""), en = text(entity.getEnValue(), ""), vi = text(entity.getViValue(), "");
        Set<String> all = new TreeSet<>();
        all.addAll(placeholders(zh)); all.addAll(placeholders(en)); all.addAll(placeholders(vi));
        return new I18nMessagePairView(entity.getMessageKey(), namespaceOf(entity.getMessageKey()), en, zh, vi,
                normalizedStatus(entity.getStatus()), versionLabel(entity.getVersionNo()), List.copyOf(all),
                MessageTranslations.read(entity.getTranslationsJson()), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private String versionLabel(Integer versionNo) {
        return "v" + Math.max(1, value(versionNo));
    }

    private void upsertIntegrity(String code, String kind, List<String> samples, int sortOrder, LocalDateTime now) {
        I18nIntegrityIssueEntity entity = integrityIssueMapper.selectOne(new LambdaQueryWrapper<I18nIntegrityIssueEntity>()
                .eq(I18nIntegrityIssueEntity::getIssueCode, code).eq(I18nIntegrityIssueEntity::getIsDeleted, 0).last("LIMIT 1"));
        if (entity == null) {
            entity = new I18nIntegrityIssueEntity(); entity.setIssueCode(code); entity.setCreatedAt(now); entity.setIsDeleted(0);
        }
        entity.setIssueKind(kind); entity.setIssueCount(samples.size()); entity.setSamplesText(String.join("\n", samples));
        entity.setStatus(samples.isEmpty() ? "fixed" : "open"); entity.setSortOrder(sortOrder); entity.setUpdatedAt(now);
        if (entity.getId() == null) integrityIssueMapper.insert(entity); else integrityIssueMapper.updateById(entity);
    }

    private I18nIntegrityIssueView toIssue(I18nIntegrityIssueEntity row) {
        return new I18nIntegrityIssueView(
                row.getIssueCode(),
                row.getIssueKind(),
                value(row.getIssueCount()),
                splitSamples(row.getSamplesText()),
                normalizedStatus(row.getStatus()));
    }

    private List<String> splitSamples(String samplesText) {
        if (!StringUtils.hasText(samplesText)) {
            return List.of();
        }
        return samplesText.lines()
                .map(String::trim)
                .filter(StringUtils::hasText)
                .toList();
    }

    private List<HelpArticleEntity> learningCourseEntities() {
        return helpArticleMapper.selectList(new LambdaQueryWrapper<HelpArticleEntity>()
                        .likeRight(HelpArticleEntity::getArticleCode, "learn.")
                        .eq(HelpArticleEntity::getIsDeleted, 0))
                .stream()
                .sorted(Comparator.comparing(HelpArticleEntity::getSortOrder, Comparator.nullsLast(Integer::compareTo))
                        .thenComparing(HelpArticleEntity::getArticleCode))
                .toList();
    }

    private Optional<HelpArticleEntity> findCourseEntity(String courseId) {
        return learningCourseEntities().stream()
                .filter(row -> courseId.equals(courseId(row.getArticleCode())))
                .findFirst();
    }

    private LearningCourseView toCourseView(HelpArticleEntity entity) {
        return toCourseView(entity, false);
    }

    private LearningCourseView toCourseView(HelpArticleEntity entity, boolean publishedOnly) {
        String id = courseId(entity.getArticleCode());
        String titleKey = "learn." + id + ".title";
        String bodyKey = "learn." + id + ".body";
        I18nMessagePairView title = (publishedOnly ? findPublishedMessagePair(titleKey) : findMessagePair(titleKey)).orElse(null);
        I18nMessagePairView body = (publishedOnly ? findPublishedMessagePair(bodyKey) : findMessagePair(bodyKey)).orElse(null);
        return toCourseView(entity, title, body);
    }

    private LearningCourseView toCourseView(HelpArticleEntity entity, I18nMessagePairView title, I18nMessagePairView body) {
        String id = courseId(entity.getArticleCode());
        String titleZh = title == null ? text(entity.getTitle(), "") : text(title.zh(), text(entity.getTitle(), ""));
        String titleEn = title == null ? "" : text(title.en(), "");
        String titleVi = title == null ? "" : text(title.vi(), "");
        String bodyZh = body == null ? text(entity.getContent(), "") : text(body.zh(), text(entity.getContent(), ""));
        String bodyEn = body == null ? "" : text(body.en(), "");
        String bodyVi = body == null ? "" : text(body.vi(), "");
        return new LearningCourseView(
                id,
                titleZh,
                toViewCategory(entity.getCategory()),
                toViewFormat(entity.getFormat()),
                toViewLevel(entity.getLevel()),
                entity.getRewardNex() == null ? null : entity.getRewardNex().stripTrailingZeros(),
                entity.getFeatured() != null && entity.getFeatured() == 1,
                value(entity.getDurationMin()) + " min",
                "v" + Math.max(1, value(entity.getVersionNo())),
                toViewCourseStatus(entity.getStatus()),
                bodyZh,
                titleZh,
                titleEn,
                bodyZh,
                bodyEn,
                readQuiz(entity.getQuizJson()),
                entity.getQuizPassScore(),
                entity.getQuizRetryLimit(),
                text(entity.getCompletionCondition(), ""),
                text(entity.getRewardEvent(), ""),
                longValue(entity.getRevision()),
                titleVi, bodyVi,
                title == null ? Map.of() : title.translations(), body == null ? Map.of() : body.translations());
    }

    private void applyQuiz(HelpArticleEntity entity, LearningCourseUpsertRequest request) {
        List<LearningQuizQuestionRequest> questions = request.quizQuestions() == null ? List.of() : request.quizQuestions();
        try {
            entity.setQuizJson(JSON.writeValueAsString(questions));
        } catch (Exception ex) {
            throw new IllegalArgumentException("LEARNING_COURSE_QUIZ_SERIALIZATION_FAILED", ex);
        }
        entity.setQuizPassScore(request.passScore());
        entity.setQuizRetryLimit(request.retryLimit());
        entity.setCompletionCondition(request.completionCondition());
        entity.setRewardEvent(request.rewardEvent());
    }

    private List<LearningQuizQuestionView> readQuiz(String quizJson) {
        if (!StringUtils.hasText(quizJson)) {
            return List.of();
        }
        try {
            List<LearningQuizQuestionRequest> rows = JSON.readValue(quizJson, new TypeReference<>() {});
            return rows.stream().map(row -> new LearningQuizQuestionView(
                    row.questionId(), row.questionZh(), row.questionEn(), row.optionsZh(), row.optionsEn(),
                    row.correctOptionIndex() == null ? 0 : row.correctOptionIndex(),
                    row.questionVi(), row.optionsVi(), row.questionTranslations(), row.optionTranslations())).toList();
        } catch (Exception ex) {
            throw new IllegalStateException("LEARNING_COURSE_QUIZ_INVALID", ex);
        }
    }

    private int nextLearningSortOrder() {
        return learningCourseEntities().stream()
                .map(HelpArticleEntity::getSortOrder)
                .filter(value -> value != null)
                .max(Integer::compareTo)
                .orElse(0) + 10;
    }

    private Set<String> placeholders(String text) {
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text == null ? "" : text);
        Set<String> values = new TreeSet<>();
        while (matcher.find()) {
            values.add(matcher.group());
        }
        return values;
    }

    private String namespaceOf(String messageKey) {
        int dot = messageKey.indexOf('.');
        return dot > 0 ? messageKey.substring(0, dot) : messageKey;
    }

    private String courseId(String articleCode) {
        int lastDot = articleCode == null ? -1 : articleCode.lastIndexOf('.');
        return lastDot >= 0 ? articleCode.substring(lastDot + 1) : text(articleCode, "");
    }

    private int parseDuration(String duration) {
        if (!StringUtils.hasText(duration)) {
            return 5;
        }
        String digits = duration.replaceAll("[^0-9]", "");
        if (!StringUtils.hasText(digits)) {
            return 5;
        }
        return Integer.parseInt(digits);
    }

    private String toDbFormat(String format) {
        return switch (format == null ? "" : format.trim().toLowerCase(Locale.ROOT)) {
            case "video" -> "video";
            case "hands-on", "interactive" -> "interactive";
            default -> "article";
        };
    }

    private int toDbCourseStatus(String status) {
        return switch (status == null ? "" : status.trim().toLowerCase(Locale.ROOT)) {
            case "published" -> 1;
            case "archived" -> 2;
            default -> 0;
        };
    }

    private String toViewCourseStatus(Integer status) {
        if (status != null && status == 1) {
            return "published";
        }
        if (status != null && status == 2) {
            return "archived";
        }
        return "draft";
    }

    private String toViewFormat(String format) {
        return switch (format == null ? "" : format.trim().toLowerCase(Locale.ROOT)) {
            case "video" -> "Video";
            case "interactive", "guide" -> "Hands-on";
            default -> "Article";
        };
    }

    private String toViewLevel(String level) {
        return switch (level == null ? "" : level.trim().toLowerCase(Locale.ROOT)) {
            case "intermediate" -> "Intermediate";
            case "advanced" -> "Advanced";
            default -> "Beginner";
        };
    }

    private String toViewCategory(String category) {
        return switch (category == null ? "" : category.trim().toLowerCase(Locale.ROOT)) {
            case "earn" -> "Earn";
            case "team" -> "Team";
            case "wealth" -> "Wealth";
            case "security" -> "Security";
            default -> "Basics";
        };
    }

    private String icon(String category) {
        return switch (category) {
            case "earn" -> "⚡";
            case "team" -> "🧬";
            case "wealth" -> "💎";
            case "security" -> "🛡";
            default -> "🚀";
        };
    }

    private String tint(String category) {
        return switch (category) {
            case "earn" -> "#8be9ff";
            case "team" -> "#f4a7ff";
            case "wealth" -> "#ffd166";
            case "security" -> "#ff9f9f";
            default -> "#c6ff3a";
        };
    }

    private String normalizedStatus(String status) {
        return StringUtils.hasText(status) ? status.trim().toLowerCase(Locale.ROOT) : "open";
    }

    private String text(String value, String fallback) {
        return StringUtils.hasText(value) ? value : fallback;
    }

    private int value(Integer value) {
        return value == null ? 0 : value;
    }

    private long longValue(Long value) {
        return value == null ? 0L : value;
    }

    private static NamespaceSeed namespace(String code, int keys, int coverage, String variants, String lastChange, int sortOrder) {
        return new NamespaceSeed(code, keys, coverage, variants, lastChange, sortOrder);
    }

    private static IssueSeed issue(String code, String kind, int count, String samples, int sortOrder) {
        return new IssueSeed(code, kind, count, samples, sortOrder);
    }

    private static FindingSeed finding(String location, String rawCopy, String suggestedKey, int sortOrder) {
        return new FindingSeed(location, rawCopy, suggestedKey, sortOrder);
    }

    private static CourseSeed course(String id, String titleZh, String titleEn, String category, String format, String level, String duration, String rewardNex, boolean featured, int sortOrder) {
        return new CourseSeed(id, titleZh, titleEn, category, format, level, duration, rewardNex, featured, sortOrder);
    }

    private record NamespaceSeed(String code, int keys, int coverage, String variants, String lastChange, int sortOrder) {
    }

    private record IssueSeed(String code, String kind, int count, String samples, int sortOrder) {
    }

    private record FindingSeed(String location, String rawCopy, String suggestedKey, int sortOrder) {
    }

    private record CourseSeed(String id, String titleZh, String titleEn, String category, String format, String level, String duration, String rewardNex, boolean featured, int sortOrder) {
    }
}
