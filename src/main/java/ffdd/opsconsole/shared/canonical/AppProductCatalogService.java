package ffdd.opsconsole.shared.canonical;

import ffdd.opsconsole.shared.i18n.AppDisplayText;

import static ffdd.opsconsole.shared.canonical.StorefrontSeriesRepresentatives.canonicalProductType;
import static ffdd.opsconsole.shared.canonical.StorefrontSeriesRepresentatives.hasValidRenderData;
import static ffdd.opsconsole.shared.canonical.StorefrontSeriesRepresentatives.purchaseStatus;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.common.boundary.ApplicationService;
import ffdd.opsconsole.device.mapper.AppTradeinMapper;
import ffdd.opsconsole.device.domain.ProductInventoryMode;
import ffdd.opsconsole.device.domain.DeviceSkuSpecifications;
import ffdd.opsconsole.commerce.mapper.CommerceAcceptanceSandboxMapper;
import ffdd.opsconsole.finance.application.FundsSandboxProfileGuard;
import ffdd.opsconsole.commerce.application.CommerceAcceptanceRun;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.shared.i18n.ProductTaglines;
import ffdd.opsconsole.platform.application.PlatformExperienceConfigService;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

/**
 * App purchase catalogue. It reads the same nx_product truth used by the quote,
 * order-submit and PC E1 catalogue paths. E1-only presentation metadata remains
 * in the administrative extension table and cannot override purchase truth.
 */
@ApplicationService
@RequiredArgsConstructor
@Slf4j
public class AppProductCatalogService {
    private static final Duration PRODUCT_IMAGE_EXPIRY = Duration.ofMinutes(15);

    private final AppTradeinMapper tradeinMapper;
    private final CommerceAcceptanceSandboxMapper commerceAcceptanceSandboxMapper;
    private final FundsSandboxProfileGuard fundsSandboxProfileGuard;
    private final CommerceAcceptanceRun commerceAcceptanceRun;
    private final ObjectMapper objectMapper;
    private final StorefrontProductReleasePolicy productReleasePolicy;
    private final ObjectStorageService storageService;
    private final StorefrontSkuImageService skuImageService;
    private final ffdd.opsconsole.device.application.SimulatedTaskPolicyService taskPolicies;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformExperienceConfigService platformExperience;
    @org.springframework.beans.factory.annotation.Autowired
    private ffdd.opsconsole.device.application.CatalogProductSeriesService catalogSeries;

    private record LadderSeries(String code, String name, String ruleFamily, String representativeProductNo) {}

    public ApiResult<Map<String, Object>> catalog() {
        return catalog(null, null);
    }

    public ApiResult<Map<String, Object>> catalog(Long userId) {
        return catalog(userId, null);
    }

    public ApiResult<Map<String, Object>> catalog(Long userId, String requestedLanguage) {
        return catalog(userId, requestedLanguage, false);
    }

    public ApiResult<Map<String, Object>> robotCatalog(long userId, String requestedLanguage) {
        return catalog(userId, requestedLanguage, true);
    }

    public ApiResult<Map<String, Object>> publishedRobotCatalog(String requestedLanguage) {
        return catalog(null, requestedLanguage, true);
    }

    private ApiResult<Map<String, Object>> catalog(Long userId, String requestedLanguage, boolean robot) {
        String locale = catalogLocale(robot ? null : userId, requestedLanguage);
        boolean developmentRuntime = false;
        if (!developmentRuntime && fundsSandboxProfileGuard.isLocalSandboxEnabled()) {
            if (userId == null || !commerceAcceptanceSandboxMapper.isSandboxUser(userId)) {
                return ApiResult.fail(403, "COMMERCE_SANDBOX_USER_REQUIRED");
            }
            return sandboxCatalog(locale);
        }
        if (!developmentRuntime && !fundsSandboxProfileGuard.isStrictProductionRuntime()) {
            return ApiResult.fail(503, "COMMERCE_SANDBOX_UNAVAILABLE");
        }
        ApiResult<Map<String, Object>> audienceFailure = robot ? null : canonicalAudienceFailure(userId, developmentRuntime);
        if (audienceFailure != null) return audienceFailure;
        try {
            List<AppTradeinMapper.CatalogTargetProduct> targets = tradeinMapper.listPurchasableCatalogTargets();
            if (targets == null) return ApiResult.fail(500, "PRODUCT_CATALOG_INVALID");
            reportPublishBlockedProducts();
            Map<String, StorefrontProductReleasePolicy.Decision> releases =
                    StorefrontSeriesRepresentatives.releaseDecisions(targets, productReleasePolicy);
            Map<String, String> taglineTranslations = taglineTranslations(targets);
            var taskLevels=taskPolicies.taskLevels(targets.stream().map(AppTradeinMapper.CatalogTargetProduct::productNo).toList());
            List<Map<String, Object>> products = new ArrayList<>();
            LocalDateTime revision = null;
            for (AppTradeinMapper.CatalogTargetProduct target : targets) {
                Long sold = StorefrontDisplaySales.total(target.sold(), target.displaySoldBase());
                if (target.liveActivityVisible() == null) {
                    return ApiResult.fail(500, "PRODUCT_CATALOG_INVALID");
                }
                var item=product(target, sold, releases.get(target.productNo()), taglineTranslations.get(target.productNo()), locale);
                item.put("liveActivityVisible", target.liveActivityVisible());
                item.put("storeSortRank", target.storeSortRank());
                item.put("taskLevels",taskLevels.get(target.productNo()));
                products.add(item);
                if (target.updatedAt() != null && (revision == null || target.updatedAt().isAfter(revision))) {
                    revision = target.updatedAt();
                }
            }
            markSeriesRepresentatives(products, targets, releases);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("source", "nx_product");
            response.put("serverCanonical", true);
            response.put("sourceEnvironment", "PRODUCTION");
            response.put("runId", "");
            response.put("revision", revision == null ? null : revision.toString());
            response.put("products", products);
            var bindings = catalogSeries.assignments();
            if (userId != null && !bindings.isEmpty())
                response.put("ownedLadderSeries", robot ? catalogSeries.robotOwnedAssignments(userId)
                        : catalogSeries.ownedAssignments(userId));
            for (var product : products) {
                String assigned = bindings.get(product.get("id"));
                if (assigned != null) product.put("catalogSeriesCode", assigned);
            }
            var representatives = StorefrontSeriesRepresentatives.select(targets, releases,
                    target -> bindings.getOrDefault(target.productNo(), target.seriesCode()));
            response.put("ladderSeries", catalogSeries.read().series().stream()
                    .filter(series -> series.enabled() && series.showInLadder())
                    .map(series -> {
                        var representative = representatives.get(series.code());
                        String name = AppDisplayText.containsHan(series.name()) ? series.code() : series.name();
                        return new LadderSeries(series.code(), name, series.ruleFamily(),
                                representative == null ? null : representative.productNo());
                    }).toList());
            return ApiResult.ok(response);
        } catch (RuntimeException ex) {
            return ApiResult.fail(500, "PRODUCT_CATALOG_INVALID");
        }
    }

    /**
     * The catalogue silently omits rows the store predicates admit but the
     * publish gate withholds. Report them with their reason so an unpublished
     * test or placeholder row is an explicit, auditable exclusion rather than an
     * unexplained absence from the user-facing catalogue.
     */
    private void reportPublishBlockedProducts() {
        List<AppTradeinMapper.CatalogPublishBlock> blocked;
        try {
            blocked = tradeinMapper.listPublishBlockedCatalogTargets();
        } catch (RuntimeException ex) {
            log.warn("Storefront publish gate report unavailable: type={}, message={}",
                    ex.getClass().getSimpleName(), ex.getMessage());
            return;
        }
        if (blocked == null || blocked.isEmpty()) return;
        for (AppTradeinMapper.CatalogPublishBlock row : blocked) {
            log.warn("Storefront publish gate withheld product={} name={} reason={}",
                    row.productNo(), row.name(), row.reason());
        }
    }

    private ApiResult<Map<String, Object>> canonicalAudienceFailure(Long userId, boolean developmentRuntime) {
        if (userId == null || userId <= 0) {
            return ApiResult.fail(403, "PRODUCT_CATALOG_PRODUCTION_USER_REQUIRED");
        }
        if (!developmentRuntime) {
            return Integer.valueOf(0).equals(tradeinMapper.activeUserEnvironment(userId))
                    ? null
                    : ApiResult.fail(403, "PRODUCT_CATALOG_PRODUCTION_USER_REQUIRED");
        }
        return Integer.valueOf(1).equals(tradeinMapper.activeUserEnvironment(userId))
                ? null
                : ApiResult.fail(403, "PRODUCT_CATALOG_DEVELOPMENT_USER_REQUIRED");
    }

    private ApiResult<Map<String, Object>> sandboxCatalog(String locale) {
        try {
            String runId = commerceAcceptanceRun.requireRunId();
            List<CommerceAcceptanceSandboxMapper.CatalogSeed> seeds = commerceAcceptanceSandboxMapper.listEligibleCatalogSeeds();
            if (seeds == null) return ApiResult.fail(500, "COMMERCE_SANDBOX_CATALOG_INVALID");
            for (CommerceAcceptanceSandboxMapper.CatalogSeed seed : seeds) commerceAcceptanceSandboxMapper.upsertCatalog(new CommerceAcceptanceSandboxMapper.CatalogSeed(
                    seed.productId(), seed.productNo(), seed.name(), seed.tier(), seed.priceUsdt(), seed.stock(), seed.sold(), seed.deviceType(),
                    seed.generation(), seed.gpuModel(), seed.vramTotalGb(), seed.hashrate(), seed.dailyUsdt(), seed.dailyNex(), seed.tagline(), seed.badge(), seed.unlockPhase(),
                    seed.power(), seed.datacenter(), seed.uptime(), seed.warranty(), seed.phoneDailyEarn(), seed.phoneDailyEarnNex(),
                    seed.featuresJson(), seed.aiImageGenPerMin(), seed.aiLlmTokensPerSec(), seed.aiVideoMinPerHour(),
                    seed.aiFineTuneMins(), seed.aiUnlocks(), seed.purchaseGateJson(), seed.inventoryMode(), runId,seed.monthlyTargetUsdt(),seed.monthlyTargetBandPct()));
            commerceAcceptanceSandboxMapper.pruneCatalog(runId);
            List<CommerceAcceptanceSandboxMapper.SandboxCatalogProduct> sandboxTargets = commerceAcceptanceSandboxMapper.listSandboxCatalog(runId);
            if (sandboxTargets == null) return ApiResult.fail(500, "COMMERCE_SANDBOX_CATALOG_INVALID");
            List<AppTradeinMapper.CatalogTargetProduct> targets = sandboxTargets.stream().map(this::sandboxTarget).toList();
            var taskLevels = taskPolicies.taskLevels(targets.stream().map(AppTradeinMapper.CatalogTargetProduct::productNo).toList());
            Map<String, String> taglineTranslations = taglineTranslations(targets);
            Map<String, StorefrontProductReleasePolicy.Decision> releases = new LinkedHashMap<>();
            List<Map<String, Object>> products = new ArrayList<>();
            for (AppTradeinMapper.CatalogTargetProduct target : targets) {
                var release = productReleasePolicy.evaluate(target.productNo(), target.unlockPhase());
                releases.put(target.productNo(), release);
                var item = product(target, target.sold(), release, taglineTranslations.get(target.productNo()), locale);
                item.put("taskLevels", taskLevels.get(target.productNo()));
                products.add(item);
            }
            markSeriesRepresentatives(products, targets, releases);
            LocalDateTime revision = targets.stream().map(AppTradeinMapper.CatalogTargetProduct::updatedAt)
                    .filter(java.util.Objects::nonNull).max(LocalDateTime::compareTo).orElse(null);
            return ApiResult.ok(Map.of("source", "mock", "catalogSource", "nx_commerce_sandbox_catalog",
                    "revision", revision == null ? "" : revision.toString(), "products", products,
                    "sourceEnvironment", "SANDBOX", "runId", runId, "serverCanonical", true));
        } catch (RuntimeException ex) {
            log.warn("Sandbox storefront catalogue projection failed: type={}, message={}",
                    ex.getClass().getSimpleName(), ex.getMessage(), ex);
            return ApiResult.fail(500, "COMMERCE_SANDBOX_CATALOG_INVALID");
        }
    }

    private AppTradeinMapper.CatalogTargetProduct sandboxTarget(CommerceAcceptanceSandboxMapper.SandboxCatalogProduct target) {
        return new AppTradeinMapper.CatalogTargetProduct(target.productNo(), target.name(), target.tier(),
                target.priceUsdt(), target.stock(), target.productType(), 0, target.gpuModel(), target.vramTotalGb(),
                target.hashrate(), target.dailyUsdt(), target.dailyNex(), target.tagline(), target.badge(), target.sold(),
                target.unlockPhase(), target.updatedAt(), target.power(), target.datacenter(), target.uptime(), target.warranty(),
                target.phoneDailyEarn(), target.phoneDailyEarnNex(), target.featuresJson(),
                target.aiImageGenPerMin(), target.aiLlmTokensPerSec(), target.aiVideoMinPerHour(), target.aiFineTuneMins(), target.aiUnlocks(),
                target.purchaseGateJson(), null, null, target.inventoryMode(), null, null, target.computePoints(),
                target.monthlyTargetUsdt(), target.monthlyTargetBandPct(), 0, true, null,
                target.seriesCode(), target.createdAt(), target.productId());
    }

    private void markSeriesRepresentatives(List<Map<String, Object>> products,
                                           List<AppTradeinMapper.CatalogTargetProduct> targets,
                                           Map<String, StorefrontProductReleasePolicy.Decision> releases) {
        var representatives = StorefrontSeriesRepresentatives.select(targets, releases);
        for (Map<String, Object> item : products) {
            var representative = representatives.get(item.get("seriesCode"));
            item.put("seriesRepresentative", representative != null && representative.productNo().equals(item.get("id")));
        }
    }

    private Map<String, Object> product(
            AppTradeinMapper.CatalogTargetProduct target,
            Number sold,
            StorefrontProductReleasePolicy.Decision release,
            String taglineTranslationsJson,
            String locale) {
        String productType = canonicalProductType(target == null ? null : target.deviceType(), target == null ? null : target.tier());
        if (!hasValidRenderData(target, sold, productType)) {
            throw new IllegalArgumentException("invalid purchasable product catalog row");
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", target.productNo());
        item.put("seriesCode", target.seriesCode());
        item.put("name", target.name());
        item.put("tier", target.tier());
        item.put("tagline", text(ProductTaglines.resolve(target.tagline(), taglineTranslationsJson, locale)));
        String badge = nullableText(target.badge());
        item.put("badge", badge);
        item.put("badgeKind", badgeKind(badge));
        boolean share = "Share".equals(target.tier());
        AppTradeinMapper.ShareYieldRange shareYield = share
                ? tradeinMapper.findShareYieldRange(target.productNo()) : null;
        boolean shareYieldAvailable = shareYield != null
                && shareYield.minPct() != null && shareYield.minPct().signum() > 0
                && shareYield.maxPct() != null
                && shareYield.maxPct().compareTo(shareYield.minPct()) >= 0;
        var purchaseStatus = purchaseStatus(target, release);
        item.put("gpu", display(target.gpuModel()));
        item.put("vram", target.vramTotalGb() == null || target.vramTotalGb() <= 0
                ? ("SHARE".equals(productType) ? "not_applicable" : "unavailable") : target.vramTotalGb() + "GB");
        item.put("hashRate", decimalText(target.hashrate()));
        item.put("power", "SHARE".equals(productType) && !StringUtils.hasText(target.power())
                ? "not_applicable" : display(target.power()));
        item.put("datacenter", "");
        item.put("uptime", DeviceSkuSpecifications.display(target.uptime()));
        boolean validDocument = DeviceSkuSpecifications.validateDocument(target.specDocumentTitle(), target.specDocumentUrl()) == null;
        item.put("specDocumentTitle", validDocument ? nullableText(target.specDocumentTitle()) : null);
        item.put("specDocumentUrl", validDocument ? nullableText(target.specDocumentUrl()) : null);
        item.put("warranty", DeviceSkuSpecifications.display(target.warranty()));
        item.put("phoneDailyEarn", DeviceSkuSpecifications.dailyDisplay(target.phoneDailyEarn(), "USDT/day"));
        item.put("phoneDailyEarnNEX", DeviceSkuSpecifications.dailyDisplay(target.phoneDailyEarnNex(), "UVT/day"));
        // Untargeted Share keeps its legacy annual-reference branch; targeted hardware shares the T/30 estimate.
        item.put("dailyEarn", target.monthlyTargetUsdt()!=null ? ffdd.opsconsole.shared.capacity.MonthlyTargetProjection.daily(target.monthlyTargetUsdt())
                : share ? BigDecimal.ZERO : target.dailyUsdt());
        item.put("monthlyEstimateUsdt",target.monthlyTargetUsdt());
        item.put("dailyEstimateLowUsdt",ffdd.opsconsole.shared.capacity.MonthlyTargetProjection.dailyLow(target.monthlyTargetUsdt(),target.monthlyTargetBandPct()));
        item.put("dailyEstimateHighUsdt",ffdd.opsconsole.shared.capacity.MonthlyTargetProjection.dailyHigh(target.monthlyTargetUsdt(),target.monthlyTargetBandPct()));
        item.put("dailyEarnNEX", target.dailyNex());
        BigDecimal uvtDelta = target.monthlyTargetBandPct() == null ? null
                : target.dailyNex().multiply(target.monthlyTargetBandPct().movePointLeft(2));
        item.put("dailyEstimateLowNex", uvtDelta == null ? null
                : target.dailyNex().subtract(uvtDelta).setScale(6, RoundingMode.HALF_UP));
        item.put("dailyEstimateHighNex", uvtDelta == null ? null
                : target.dailyNex().add(uvtDelta).setScale(6, RoundingMode.HALF_UP));
        item.put("shareYieldMin", shareYieldAvailable ? shareYield.minPct() : null);
        item.put("shareYieldMax", shareYieldAvailable ? shareYield.maxPct() : null);
        item.put("price", target.priceUsdt());
        item.put("computePoints", target.computePoints());
        item.put("sold", sold);
        item.put("imageUrl", approvedProductImageUrl(target));
        item.put("videoUrl", approvedProductVideoUrl(target));
        item.put("productType", productType);
        item.put("inventoryMode", target.inventoryMode());
        item.put("stock", displayedStock(target));
        item.put("features", StorefrontSeriesRepresentatives.features(objectMapper, target.featuresJson()));
        item.put("ai", ai(target));
        item.put("status", "active");
        item.put("available", purchaseStatus.available());
        // Preserve the release policy's server decision verbatim. Specification
        // certification is an independent fail-closed purchase gate and must
        // never hide an E1 phase decision from the App/PC projections.
        item.put("releaseState", release.reason());
        item.put("releasePhaseId", nullableText(release.releasePhaseId()));
        // E1 database ids and H1 P1-P6 codes are different namespaces. Never
        // make the App compare those ids again; availability above is canonical.
        item.put("unlocksAtPhase", null);
        // Historical client-only gates are deliberately not projected until every quote/order
        // path enforces the same eligibility and quota rules on the server.
        item.put("purchaseGate", null);
        item.put("purchaseBlocked", purchaseStatus.blockedReason() != null);
        item.put("purchaseBlockedReason", purchaseStatus.blockedReason());
        return item;
    }

    private static Integer displayedStock(AppTradeinMapper.CatalogTargetProduct target) {
        if (ProductInventoryMode.isUnlimited(target.inventoryMode())) return null;
        int stock = target.stock();
        int step = stock >= 1_000_000 ? 100_000 : stock >= 10_000 ? 1_000 : stock >= 100 ? 100 : 1;
        return stock - stock % step;
    }

    private String catalogLocale(Long userId, String requestedLanguage) {
        List<String> enabled = platformExperience == null
                ? InterfaceLanguages.CODES : platformExperience.interfaceLanguages();
        if (StringUtils.hasText(requestedLanguage)) {
            String requested = InterfaceLanguages.baseCode(requestedLanguage);
            return enabled.contains(requested) ? requested : "en";
        }
        String account = InterfaceLanguages.baseCode(userId == null ? null : tradeinMapper.userLanguage(userId));
        return enabled.contains(account) ? account : "en";
    }

    private Map<String, String> taglineTranslations(List<AppTradeinMapper.CatalogTargetProduct> targets) {
        return taglineTranslationsByProductNo(targets == null ? List.of()
                : targets.stream().map(AppTradeinMapper.CatalogTargetProduct::productNo).toList());
    }

    private Map<String, String> taglineTranslationsByProductNo(List<String> productNos) {
        if (productNos == null || productNos.isEmpty()) return Map.of();
        Map<String, String> result = new LinkedHashMap<>();
        List<AppTradeinMapper.TaglineTranslations> stored = tradeinMapper.listTaglineTranslations(productNos);
        if (stored != null) {
            for (AppTradeinMapper.TaglineTranslations row : stored) {
                result.put(row.productNo(), row.taglineTranslationsJson());
            }
        }
        return result;
    }

    /**
     * The catalog may expose only a fresh, short-lived URL for a controlled E1
     * SKU medium. Persisted preview URLs are intentionally ignored: they expire
     * and might not refer to a product medium. There is no durable asset-to-SKU
     * ownership relation today, so matching identities only prove that the E1
     * record is self-consistent; explicitly authorized E1 SKU media may be
     * reused by another SKU within the same controlled namespace.
     */
    private String approvedProductImageUrl(AppTradeinMapper.CatalogTargetProduct target) {
        return approvedProductMediaUrl(target, false);
    }

    private String approvedProductVideoUrl(AppTradeinMapper.CatalogTargetProduct target) {
        return approvedProductMediaUrl(target, true);
    }

    private String approvedProductMediaUrl(
            AppTradeinMapper.CatalogTargetProduct target,
            boolean video) {
        if (target == null || !StringUtils.hasText(target.imageAssetId()) || !StringUtils.hasText(target.imageObjectKey())) {
            return null;
        }
        String objectKey = target.imageObjectKey().trim();
        if (!ManagedSkuMediaIdentity.isCanonicalPair(target.imageAssetId(), objectKey)
                || (video ? !ManagedSkuMediaIdentity.isApprovedVideoObjectKey(objectKey)
                : !ManagedSkuMediaIdentity.isApprovedImageObjectKey(objectKey))) return null;
        try {
            String url = video ? storageService.presignGet(objectKey, PRODUCT_IMAGE_EXPIRY)
                    : skuImageService.issueUrl(target.productNo(), target.imageAssetId(), objectKey,
                            PRODUCT_IMAGE_EXPIRY);
            URI parsed = URI.create(url);
            if ((!"http".equalsIgnoreCase(parsed.getScheme()) && !"https".equalsIgnoreCase(parsed.getScheme()))
                    || !StringUtils.hasText(parsed.getHost()) || parsed.getUserInfo() != null || parsed.getFragment() != null) {
                return null;
            }
            return url;
        } catch (RuntimeException ex) {
            log.warn("Storefront SKU media presign failed for product={}", target.productNo());
            return null;
        }
    }

    private Map<String, Object> ai(AppTradeinMapper.CatalogTargetProduct target) {
        if (target.aiImageGenPerMin() == null && target.aiLlmTokensPerSec() == null
                && target.aiVideoMinPerHour() == null && target.aiFineTuneMins() == null
                && !StringUtils.hasText(target.aiUnlocks())) {
            return null;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("imageGenPerMin", target.aiImageGenPerMin());
        value.put("llmTokensPerSec", target.aiLlmTokensPerSec());
        value.put("videoMinPerHour", target.aiVideoMinPerHour());
        value.put("fineTuneMins", target.aiFineTuneMins());
        value.put("unlocks", nullableText(target.aiUnlocks()));
        return value;
    }

    private Map<String, Object> object(String json) {
        if (!StringUtils.hasText(json)) return null;
        try {
            Map<String, Object> value = objectMapper.readValue(json, new TypeReference<>() { });
            if (value == null) throw new IllegalArgumentException("invalid product object metadata");
            return value;
        } catch (Exception ex) {
            throw new IllegalArgumentException("invalid product object metadata", ex);
        }
    }

    private String text(String value) {
        return value == null ? "" : value;
    }

    private String display(String value) {
        return StringUtils.hasText(value) ? value.trim() : "unavailable";
    }

    private String nullableText(String value) {
        return StringUtils.hasText(value) ? value : null;
    }

    private static String badgeKind(String badge) {
        if (badge == null) return null;
        String label = Normalizer.normalize(badge, Normalizer.Form.NFKC)
                .replaceAll("(?U)\\s+", " ").trim().toLowerCase(Locale.ROOT);
        return switch (label) {
            case "" -> null;
            case "recommended", "推荐", "đề xuất", "рекомендуем",
                    "ұсынылады", "tavsiya", "rekomendasi", "disyorkan",
                    "mungkahi" -> "recommended";
            case "best seller", "热销", "bán chạy nhất", "bán chạy",
                    "хит продаж", "хит", "xit", "terlaris",
                    "pinakamabenta" -> "bestSeller";
            case "trending", "上升", "正热", "xu hướng",
                    "đang hot", "в тренде", "танымал", "ommabop",
                    "naik daun", "sohor kini" -> "trending";
            case "upgrade pick", "升级首选", "nên nâng cấp", "для улучшения",
                    "жаңарту үшін", "жақсартуға ұсынылады", "yangilash uchun", "pilihan upgrade", "pilihan naik taraf",
                    "pang-upgrade", "lựa chọn nâng cấp" -> "upgradePick";
            case "flagship", "旗舰", "hàng đầu", "флагман",
                    "flagman", "unggulan", "perdana" -> "flagship";
            case "low barrier", "低门槛", "rào cản thấp", "лёгкий старт",
                    "төмен кіру шегі", "oson boshlash", "mudah mulai", "mudah dimulakan",
                    "mababang entry" -> "lowBarrier";
            default -> "custom";
        };
    }

    private String decimalText(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
