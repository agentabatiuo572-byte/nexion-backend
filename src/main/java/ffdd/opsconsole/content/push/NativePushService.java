package ffdd.opsconsole.content.push;

import ffdd.opsconsole.content.push.mapper.NativePushMapper;
import ffdd.opsconsole.content.push.mapper.NativePushMapper.Installation;
import ffdd.opsconsole.content.push.mapper.NativePushMapper.Notification;
import ffdd.opsconsole.device.application.AppTaskAssignmentService;
import ffdd.opsconsole.shared.config.StorageTime;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.security.CurrentAppSessionService;
import ffdd.opsconsole.shared.security.UserAuthEnvironment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NativePushService {
    public static final String TEST_APNS_TOPIC = "ai.uvel.app.test";
    public static final String PRODUCTION_ANDROID_PACKAGE = "ai.uvel.app";
    public static final String PRODUCTION_IOS_BUNDLE = "ai.uvel.app";
    public static final String TEST_ANDROID_PACKAGE = "ai.uvel.app.test";
    private static final String EARNING_RECEIPT_ROUTE = "/pages/me/receipts?receiptNo=";
    private static final String EARNING_FINANCE_ROUTE = "/pages/me/notifications?section=notifications&filter=finance";
    private final NativePushMapper mapper;
    private final CurrentAppSessionService sessions;
    @Autowired private AppTaskAssignmentService taskAssignments;
    @Autowired private Environment environment;

    public NativePushService(NativePushMapper mapper, CurrentAppSessionService sessions) {
        this.mapper = mapper;
        this.sessions = sessions;
    }

    public record Registration(String clientId, String provider, String platform, String permission, String appVersion,
            String apnsTopic, Integer appBuild, Object timeZone, Object capabilities) {
        public Registration(String clientId, String provider, String platform, String permission, String appVersion) {
            this(clientId, provider, platform, permission, appVersion, null, null, null, null);
        }
        public Registration(String clientId, String provider, String platform, String permission, String appVersion, String apnsTopic) {
            this(clientId, provider, platform, permission, appVersion, apnsTopic, null, null, null);
        }
        public Registration(String clientId, String provider, String platform, String permission, String appVersion,
                String apnsTopic, Integer appBuild) {
            this(clientId, provider, platform, permission, appVersion, apnsTopic, appBuild, null, null);
        }
    }
    public record Route(String notificationId, String route) { }

    @Transactional
    public void register(Authentication auth, String id, String token, Registration request) {
        checkId(id);
        if (request == null || !validNativeToken(request.provider(), request.platform(), request.clientId())
                || !("android".equals(request.platform()) || "ios".equals(request.platform()))
                || !("granted".equals(request.permission()) || "denied".equals(request.permission()) || "unknown".equals(request.permission()))
                || request.appVersion() == null || request.appVersion().length() > 64
                || (request.appBuild() != null && (request.appBuild() < 1
                    || (!"android".equals(request.platform()) && !TEST_APNS_TOPIC.equals(request.apnsTopic())
                        && !UserAuthEnvironment.hasSingleActiveProfile(environment, "prod"))))
                || (request.apnsTopic() != null && !("APNS".equals(request.provider()) && TEST_APNS_TOPIC.equals(request.apnsTopic()))))
            throw new BizException(400, "INVALID_PUSH_REGISTRATION");
        String hash = hashToken(token);
        var session = sessions.requireCurrent(auth, id, false);
        Installation old = mapper.lockInstallation(id);
        if (old != null) requireToken(old, hash);
        String cidOwner = mapper.tokenOwner(request.provider(), canonicalToken(request));
        if (cidOwner != null && !id.equals(cidOwner)) throw new BizException(409, "PUSH_TOKEN_ALREADY_BOUND");
        Installation next = new Installation(id, canonicalToken(request), request.provider(), hash, session.getUserId(), session.getSessionChainId(),
                request.platform(), request.permission(), request.appVersion(), old == null ? 1 : old.bindingEpoch(), true,
                request.apnsTopic(), request.appBuild(), normalizedTimeZone(request.timeZone()),
                normalizedCapabilities(request.capabilities()));
        try {
            if (old == null) mapper.insert(next);
            else {
                boolean changed = !old.active() || !Objects.equals(old.userId(), next.userId())
                        || !Objects.equals(old.sessionChainId(), next.sessionChainId())
                        || !old.provider().equals(next.provider()) || !old.clientId().equals(next.clientId()) || !old.permission().equals(next.permission())
                        || !old.platform().equals(next.platform()) || !Objects.equals(old.apnsTopic(), next.apnsTopic());
                if (changed) mapper.cancelPending(id);
                mapper.update(next, changed ? 1 : 0);
            }
        } catch (DuplicateKeyException raced) {
            throw new BizException(409, "PUSH_BINDING_CONFLICT_RETRY");
        }
    }

    @Transactional
    public void remove(Authentication auth, String id, String token) {
        checkId(id);
        var session = sessions.requireCurrent(auth, id, false);
        Installation old = mapper.lockInstallation(id);
        if (old == null) return;
        requireToken(old, hashToken(token));
        if (!Objects.equals(old.userId(), session.getUserId()) || !Objects.equals(old.sessionChainId(), session.getSessionChainId()))
            throw new BizException(403, "PUSH_BINDING_NOT_OWNED");
        mapper.deactivate(id);
        mapper.cancelPending(id);
    }

    @Transactional
    public Route resolve(Authentication auth, long notificationId) {
        long user = sessions.requireSession(auth).getUserId();
        return ownedRoute(notificationId, user);
    }

    @Transactional
    public int opened(Authentication auth, long notificationId, String installationId) {
        checkId(installationId);
        var session = sessions.requireCurrent(auth, installationId, false);
        ownedRoute(notificationId, session.getUserId());
        Installation i = mapper.lockInstallation(installationId);
        if (i == null || !i.active() || !Objects.equals(i.userId(), session.getUserId())
                || !Objects.equals(i.sessionChainId(), session.getSessionChainId())) throw new BizException(403, "PUSH_BINDING_NOT_OWNED");
        return mapper.opened(notificationId, i);
    }

    static Route route(Notification n) {
        return route(n, Instant.now());
    }

    static Route route(Notification n, Instant now) {
        if (n == null) throw new BizException(404, "PUSH_NOTIFICATION_NOT_FOUND");
        if (n.type().startsWith("EARNING_") && n.createdAt() != null
                && n.createdAt().plusDays(7).isBefore(LocalDateTime.ofInstant(now, StorageTime.ZONE))) {
            return new Route(Long.toString(n.id()), EARNING_FINANCE_ROUTE);
        }
        String route = n.ctaHref();
        if (n.isNova()) {
            String page = switch (route == null ? "" : route) {
                case "", "NONE" -> "";
                case "/team" -> "/pages/team/team";
                case "/earn" -> "/pages/earn/earn";
                default -> throw new BizException(409, "PUSH_ROUTE_UNAVAILABLE");
            };
            return new Route(Long.toString(n.id()), page);
        }
        boolean allowed = route != null && switch (n.type()) {
            case "DEVICE_EXPIRY" -> route.equals("/pages/me/trial") || route.matches("/pages/earn/device-detail\\?id=[0-9]{1,18}");
            case "DEVICE_ALERT" -> route.matches("/pages/earn/device-detail\\?id=[0-9]{1,18}");
            case "FUNDS_RESULT" -> route.equals("/pages/me/wallet-bills")
                || route.equals("/pages/store/orders")
                || route.matches("/pages/store/order-detail\\?id=[A-Za-z0-9_-]{1,96}")
                || route.matches("/pages/me/wallet-withdraw-tracking\\?id=WD-[A-Z0-9]{1,93}");
            case "ACCOUNT_SECURITY" -> route.equals("/pages/me/security");
            case "SUPPORT_REPLY" -> route.matches("/pages/support/chat\\?cid=[A-Za-z0-9_-]{1,96}");
            case "APP_UPDATE" -> route.equals("/pages/me/app-update");
            case "EARNING_FIRST", "EARNING_REALTIME" ->
                    route.matches("/pages/me/receipts\\?receiptNo=[A-Za-z0-9._:-]{1,96}");
            case "EARNING_DAILY" -> route.equals(EARNING_FINANCE_ROUTE);
            case "EARNING_HALF_HOURLY" ->
                    route.equals(EARNING_FINANCE_ROUTE)
                            || route.matches("/pages/me/receipts\\?receiptNo=[A-Za-z0-9._:-]{1,96}");
            default -> false;
        };
        if (!allowed) throw new BizException(409, "PUSH_ROUTE_UNAVAILABLE");
        return new Route(Long.toString(n.id()), route);
    }

    Route earningRoute(Notification notification, long user) {
        Route target = route(notification);
        if (target.route().startsWith(EARNING_RECEIPT_ROUTE)) {
            String receiptNo = target.route().substring(EARNING_RECEIPT_ROUTE.length());
            if (!receiptNo.equals(mapper.earningReceiptNo(notification.id(), user))
                    || !taskAssignments.isReceiptReadable(user, receiptNo)) {
                return new Route(target.notificationId(), EARNING_FINANCE_ROUTE);
            }
        }
        return target;
    }

    private Route ownedRoute(long notificationId, long user) {
        Notification notification = mapper.ownedNotification(notificationId, user);
        if (notification != null && notification.type().startsWith("EARNING_")) {
            return earningRoute(notification, user);
        }
        Route target = route(notification);
        String path = target.route();
        if (path.startsWith("/pages/earn/device-detail?id=")
                && mapper.ownedDevice(Long.parseLong(path.substring(path.indexOf('=') + 1)), user) == 0)
            throw new BizException(404, "PUSH_TARGET_NOT_FOUND");
        if (path.startsWith("/pages/support/chat?cid=")
                && mapper.ownedConversation(path.substring(path.indexOf('=') + 1), user) == 0)
            throw new BizException(404, "PUSH_TARGET_NOT_FOUND");
        if (path.startsWith("/pages/me/wallet-withdraw-tracking?id=")
                && mapper.ownedWithdrawal(path.substring(path.indexOf('=') + 1), user) == 0)
            throw new BizException(404, "PUSH_TARGET_NOT_FOUND");
        if (path.startsWith("/pages/store/order-detail?id=")
                && mapper.ownedOrder(path.substring(path.indexOf('=') + 1), user) == 0)
            throw new BizException(404, "PUSH_TARGET_NOT_FOUND");
        return target;
    }

    static String normalizedTimeZone(Object value) {
        return value instanceof String text ? normalizedTimeZone(text) : null;
    }

    static String normalizedTimeZone(String value) {
        if (value == null || value.isBlank() || value.length() > 64
                || !ZoneId.getAvailableZoneIds().contains(value)) return null;
        try {
            return ZoneId.of(value).getId();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static String normalizedCapabilities(Object value) {
        if (!(value instanceof List<?> entries)) return "[]";
        List<String> values = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof String text)) return "[]";
            values.add(text);
        }
        return normalizedCapabilities(values);
    }

    static String normalizedCapabilities(List<String> values) {
        if (values == null || values.size() > 24) return "[]";
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || !value.matches("[a-z0-9_]{1,64}")) return "[]";
            normalized.add(value);
        }
        if (normalized.isEmpty()) return "[]";
        return "[\"" + String.join("\",\"", normalized) + "\"]";
    }

    static boolean validNativeToken(String provider, String platform, String token) {
        if (token == null || token.length() > 4096) return false;
        if ("APNS".equals(provider) && "ios".equals(platform)) return token.length() % 2 == 0 && token.matches("[a-fA-F0-9]+");
        // Native FCM registration tokens contain the installation prefix and colon; old UniPush CIDs cannot pass.
        return "FCM".equals(provider) && "android".equals(platform)
                && token.length() >= 100 && token.matches("[A-Za-z0-9_-]+:[A-Za-z0-9_:-]+");
    }

    private static String canonicalToken(Registration request) {
        return "APNS".equals(request.provider()) ? request.clientId().toLowerCase(java.util.Locale.ROOT) : request.clientId();
    }

    private static void checkId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{8,128}")) throw new BizException(400, "INVALID_INSTALLATION_ID");
    }

    static String hashToken(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43,128}")) throw new BizException(403, "PUSH_BINDING_TOKEN_REQUIRED");
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void requireToken(Installation old, String hash) {
        if (!MessageDigest.isEqual(old.bindingTokenHash().getBytes(StandardCharsets.US_ASCII), hash.getBytes(StandardCharsets.US_ASCII)))
            throw new BizException(403, "PUSH_BINDING_PROOF_REQUIRED");
    }
}
