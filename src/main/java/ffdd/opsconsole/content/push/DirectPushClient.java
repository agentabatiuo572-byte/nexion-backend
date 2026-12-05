package ffdd.opsconsole.content.push;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import javax.naming.ldap.LdapName;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Direct FCM HTTP v1 and APNs HTTP/2. Provider acceptance never asserts device delivery. */
@Component
public class DirectPushClient {
    public record Result(String status, String code, String taskId, int retryAfterSeconds) {
        public Result(String status, String code, String taskId) { this(status, code, taskId, 0); }
    }
    private static final URI OAUTH = URI.create("https://oauth2.googleapis.com/token");
    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private final ObjectMapper json;
    private final Environment env;
    private final HttpClient http;
    private HttpClient testApnsHttp;
    private final TokenCache cache = new TokenCache();
    // Accessed only under this client's synchronized authentication methods/response reset.
    private static final class TokenCache {
        String oauthToken, oauthIdentity, apnsToken, apnsIdentity;
        long oauthExpiry, apnsExpiry;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DirectPushClient(ObjectMapper json, Environment env) {
        this(json, env, HttpClient.newBuilder().version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    DirectPushClient(ObjectMapper json, Environment env, HttpClient http) { this.json=json; this.env=env; this.http=http; }

    public String configurationState() {
        if (!enabled()) return "DISABLED";
        return "FCM=" + configurationState("FCM") + ";APNS=" + configurationState("APNS");
    }
    public String configurationState(String provider) {
        return configurationState(provider, enabled());
    }

    private String configurationState(String provider, boolean enabled) {
        if (!enabled) return "DISABLED";
        try {
            if ("FCM".equals(provider)) {
                String project = property("fcm.project-id");
                if (!project.matches("[a-z][a-z0-9-]{4,62}")) return "MISSING_OR_INVALID_CONFIG";
                JsonNode key = serviceAccount();
                if (!"service_account".equals(key.path("type").asText()) || !key.path("client_email").asText().matches("[^@\\s]+@[^@\\s]+")
                        || !project.equals(key.path("project_id").asText())) return "MISSING_OR_INVALID_CONFIG";
                privateKey(key.path("private_key").asText(), "RSA");
            } else if ("APNS".equals(provider)) {
                if (!property("apns.key-id").matches("[A-Z0-9]{10}") || !property("apns.team-id").matches("[A-Z0-9]{10}")
                        || !property("apns.topic").matches("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
                        || !Set.of("sandbox","production").contains(property("apns.environment"))) return "MISSING_OR_INVALID_CONFIG";
                var key = (java.security.interfaces.ECPrivateKey) privateKey(readSecureFile("apns.private-key-file"), "EC");
                if (key.getParams().getOrder().bitLength()!=256) return "MISSING_OR_INVALID_CONFIG";
            } else return "UNSUPPORTED_PROVIDER";
            return "CONFIGURED";
        } catch (Exception invalid) { return "MISSING_OR_INVALID_CONFIG"; }
    }
    private boolean enabled() { return env.getProperty("native-push.enabled",Boolean.class,false); }
    private String property(String name) { return env.getProperty("native-push."+name, ""); }
    private String readSecureFile(String name) throws Exception {
        Path path=Path.of(property(name));
        if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path)>65536) throw new IllegalArgumentException("INVALID_KEY_FILE");
        return Files.readString(path,StandardCharsets.UTF_8);
    }
    private JsonNode serviceAccount() throws Exception { return json.readTree(readSecureFile("fcm.service-account-file")); }

    public Result send(long deliveryId, long notificationId, String provider, String token, String language) {
        return send(deliveryId, notificationId, provider, token, Map.of("title","UVEL","body",message(language)), null, false);
    }

    Result send(long deliveryId, long notificationId, String provider, String token, Map<String,String> alert, String apnsTopic,
                boolean showConfiguredAlert) {
        return send(deliveryId, notificationId, provider, token, alert, apnsTopic, showConfiguredAlert, null, null);
    }

    Result send(long deliveryId, long notificationId, String provider, String token, Map<String,String> alert, String apnsTopic,
                boolean showConfiguredAlert, Instant expiresAt, String threadId) {
        return send(deliveryId, notificationId, provider, token, alert, apnsTopic, showConfiguredAlert, expiresAt, threadId, enabled(), null);
    }

    Result sendProductionAndroidSupport(long deliveryId, long notificationId, String token, String summary) {
        boolean enabled = ffdd.opsconsole.shared.security.UserAuthEnvironment.hasSingleActiveProfile(env, "prod")
                && env.getProperty("native-push.support-android.enabled", Boolean.class, false);
        return send(deliveryId, notificationId, "FCM", token, Map.of("title", "UVEL", "body", summary),
                null, true, null, null, enabled, NativePushService.PRODUCTION_ANDROID_PACKAGE);
    }

    Result sendAndroidUpdate(long deliveryId, long notificationId, String token, Map<String,String> alert, String packageName) {
        return send(deliveryId, notificationId, "FCM", token, alert, null, true, null, null, enabled(), packageName);
    }

    private Result send(long deliveryId, long notificationId, String provider, String token, Map<String,String> alert, String apnsTopic,
                        boolean showConfiguredAlert, Instant expiresAt, String threadId, boolean enabled, String androidPackage) {
        boolean testApns = apnsTopic != null;
        if (testApns && !("APNS".equals(provider) && NativePushService.TEST_APNS_TOPIC.equals(apnsTopic)
                && Boolean.TRUE.equals(env.getProperty("nexion.deployment.public-test", Boolean.class))))
            return new Result("BLOCKED","APNS_TOPIC_NOT_CONFIGURED",null);
        String state = testApns ? (enabled ? "CONFIGURED" : "DISABLED") : configurationState(provider, enabled);
        if (!"CONFIGURED".equals(state)) return new Result("BLOCKED",state,null);
        if (!NativePushService.validNativeToken(provider,"FCM".equals(provider)?"android":"ios",token))
            return new Result("INVALID_TOKEN","INVALID_NATIVE_TOKEN",null);
        if (expiresAt != null && !Instant.now().isBefore(expiresAt)) {
            return new Result("CANCELLED","PUSH_EXPIRED",null);
        }
        boolean sending=false;
        try {
            Map<String,String> data=new java.util.HashMap<>(Map.of("notificationId",Long.toString(notificationId),"deliveryId",Long.toString(deliveryId)));
            HttpClient transport = http;
            HttpRequest request;
            if ("FCM".equals(provider)) {
                if (showConfiguredAlert) data.put("displayCopy", "configured");
                String access=accessToken();
                if (expiresAt != null && !Instant.now().isBefore(expiresAt)) {
                    return new Result("CANCELLED","PUSH_EXPIRED",null);
                }
                long ttl = expiresAt == null ? 3600 : Math.max(1, expiresAt.getEpochSecond() - Instant.now().getEpochSecond());
                Map<String,Object> android = new java.util.HashMap<>(Map.of("priority", "high", "ttl", ttl + "s",
                        "notification", Map.of("channel_id", "uvel_notifications")));
                if (androidPackage != null) android.put("restricted_package_name", androidPackage);
                String body=json.writeValueAsString(Map.of("message",Map.of("token",token,"notification",alert,"data",data,"android",android)));
                request=request(URI.create("https://fcm.googleapis.com/v1/projects/"+property("fcm.project-id")+"/messages:send"),body)
                        .header("Authorization","Bearer "+access).build();
            } else {
                Map<String,Object> aps=new java.util.HashMap<>();
                aps.put("alert",alert); aps.put("sound","default");
                if (threadId != null && !threadId.isBlank()) aps.put("thread-id", threadId);
                String body=json.writeValueAsString(Map.of("aps",aps,
                        "notificationId",data.get("notificationId"),"deliveryId",data.get("deliveryId")));
                String host = !testApns && "sandbox".equals(property("apns.environment"))
                        ? "api.sandbox.push.apple.com" : "api.push.apple.com";
                var builder = request(URI.create("https://"+host+"/3/device/"+token),body).version(HttpClient.Version.HTTP_2)
                        .header("apns-topic",testApns ? apnsTopic : property("apns.topic"))
                        .header("apns-push-type","alert").header("apns-priority","10")
                        .header("apns-expiration",Long.toString(expiresAt == null
                                ? Instant.now().plusSeconds(3600).getEpochSecond() : expiresAt.getEpochSecond()));
                if (testApns) transport = testApnsTransport();
                else builder.header("authorization","bearer "+apnsJwt());
                if (expiresAt != null && !Instant.now().isBefore(expiresAt)) {
                    return new Result("CANCELLED","PUSH_EXPIRED",null);
                }
                request = builder.build();
            }
            sending=true;
            HttpResponse<byte[]> response=transport.send(request, ignored -> new LimitedResponse());
            return "FCM".equals(provider)?fcmResponse(response):apnsResponse(response);
        } catch (AuthFailure failure) { return failure.result; }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return new Result(sending?"UNKNOWN":"RETRY", "PROVIDER_INTERRUPTED",null);
        } catch (Exception failure) {
            // Exceptions may embed bearer tokens, private material or full device URLs. Do not log them.
            return new Result(sending?"UNKNOWN":"BLOCKED", sending?"PROVIDER_OUTCOME_UNKNOWN":"PROVIDER_AUTH_UNAVAILABLE",null);
        }
    }

    private synchronized HttpClient testApnsTransport() throws Exception {
        if (testApnsHttp != null) return testApnsHttp;
        Path path = Path.of(property("apns.test-pkcs12-file"));
        if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path)>65536)
            throw new IllegalArgumentException("INVALID_TEST_APNS_CERTIFICATE");
        char[] password = readSecureFile("apns.test-pkcs12-password-file").strip().toCharArray();
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(path)) { store.load(input,password); }
            String alias = store.aliases().nextElement();
            if (store.size() != 1 || !store.isKeyEntry(alias)) throw new IllegalArgumentException("INVALID_TEST_APNS_KEYSTORE");
            var certificate = (X509Certificate) store.getCertificate(alias);
            certificate.checkValidity();
            String commonName = "Apple Push Services: " + NativePushService.TEST_APNS_TOPIC;
            if (new LdapName(certificate.getSubjectX500Principal().getName()).getRdns().stream()
                    .noneMatch(rdn -> "CN".equals(rdn.getType()) && commonName.equals(rdn.getValue())))
                throw new IllegalArgumentException("INVALID_TEST_APNS_TOPIC");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
            testApnsHttp = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_2)
                    .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
            return testApnsHttp;
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
    }
    private HttpRequest.Builder request(URI uri,String body) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body,StandardCharsets.UTF_8));
    }

    private synchronized String accessToken() throws Exception {
        JsonNode account=serviceAccount();
        String identity=property("fcm.project-id")+account.toString();
        long now=Instant.now().getEpochSecond();
        if (identity.equals(cache.oauthIdentity) && cache.oauthToken!=null && now<cache.oauthExpiry) return cache.oauthToken;
        String assertion=jwt(Map.of("alg","RS256","typ","JWT"),Map.of("iss",account.path("client_email").asText(),
                "scope",SCOPE,"aud",OAUTH.toString(),"iat",now,"exp",now+3600),privateKey(account.path("private_key").asText(),"RSA"),"SHA256withRSA");
        HttpRequest request=HttpRequest.newBuilder(OAUTH).timeout(Duration.ofSeconds(10)).header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion="
                        +URLEncoder.encode(assertion,StandardCharsets.UTF_8))).build();
        HttpResponse<byte[]> response;
        try { response=http.send(request,ignored -> new LimitedResponse()); }
        catch (java.io.IOException unavailable) { throw new AuthFailure(new Result("RETRY","FCM_OAUTH_UNAVAILABLE",null)); }
        if (response.statusCode()!=200) throw new AuthFailure(new Result(response.statusCode()==429 || response.statusCode()>=500?"RETRY":"BLOCKED",
                "FCM_OAUTH_HTTP_"+response.statusCode(),null,retryAfter(response)));
        JsonNode value=json.readTree(response.body());
        String access=value.path("access_token").asText(); long expires=value.path("expires_in").asLong();
        if (!"Bearer".equalsIgnoreCase(value.path("token_type").asText()) || !access.matches("[A-Za-z0-9._~+/-]{10,8192}=*") || expires<=60)
            throw new AuthFailure(new Result("BLOCKED","FCM_OAUTH_INVALID_RESPONSE",null));
        cache.oauthToken=access; cache.oauthIdentity=identity; cache.oauthExpiry=now+Math.min(expires,3600)-60;
        return access;
    }
    private synchronized String apnsJwt() throws Exception {
        String pem=readSecureFile("apns.private-key-file");
        String identity=property("apns.key-id")+property("apns.team-id")+pem;
        long now=Instant.now().getEpochSecond();
        if (identity.equals(cache.apnsIdentity) && cache.apnsToken!=null && now<cache.apnsExpiry) return cache.apnsToken;
        cache.apnsToken=jwt(Map.of("alg","ES256","kid",property("apns.key-id")),Map.of("iss",property("apns.team-id"),"iat",now),
                privateKey(pem,"EC"),"SHA256withECDSAinP1363Format");
        cache.apnsIdentity=identity; cache.apnsExpiry=now+3000; return cache.apnsToken;
    }
    private String jwt(Map<String,Object> header,Map<String,Object> claims,PrivateKey key,String algorithm) throws Exception {
        var encoder=Base64.getUrlEncoder().withoutPadding();
        String input=encoder.encodeToString(json.writeValueAsBytes(header))+"."+encoder.encodeToString(json.writeValueAsBytes(claims));
        Signature signature=Signature.getInstance(algorithm); signature.initSign(key); signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input+"."+encoder.encodeToString(signature.sign());
    }
    static PrivateKey privateKey(String pem,String type) throws Exception {
        String content=pem.replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----","").replaceAll("\\s","");
        return KeyFactory.getInstance(type).generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(content)));
    }
    private Result fcmResponse(HttpResponse<byte[]> response) throws Exception {
        int status=response.statusCode();
        if (status==429 || status==500 || status==503) return new Result("RETRY","FCM_HTTP_"+status,null,Math.max(60,retryAfter(response)));
        if (status==401) synchronized(this) { cache.oauthToken=null; }
        JsonNode value;
        try { value=json.readTree(response.body()); }
        catch (Exception malformed) { return new Result(status==200?"UNKNOWN":"BLOCKED","FCM_HTTP_"+status+"_INVALID_RESPONSE",null); }
        if (value==null) return new Result(status==200?"UNKNOWN":"BLOCKED","FCM_HTTP_"+status+"_INVALID_RESPONSE",null);
        if (status==200) {
            String name=value.path("name").asText();
            String prefix="projects/"+property("fcm.project-id")+"/messages/";
            return name.startsWith(prefix) && name.length()>prefix.length() && name.length()<=512
                    ?new Result("ACCEPTED","FCM_ACCEPTED",name):new Result("UNKNOWN","FCM_MISSING_RECEIPT",null);
        }
        String code="";
        for (JsonNode detail:value.path("error").path("details"))
            if ("type.googleapis.com/google.firebase.fcm.v1.FcmError".equals(detail.path("@type").asText())) code=detail.path("errorCode").asText();
        if ("UNREGISTERED".equals(code)) return new Result("INVALID_TOKEN","FCM_"+code,null);
        return new Result("BLOCKED","FCM_HTTP_"+status,null);
    }
    private Result apnsResponse(HttpResponse<byte[]> response) throws Exception {
        int status=response.statusCode();
        if (response.version()!=HttpClient.Version.HTTP_2) return new Result("UNKNOWN","APNS_HTTP2_REQUIRED",null);
        if (status==200) {
            String id=response.headers().firstValue("apns-id").orElse("");
            return id.matches("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
                    ?new Result("ACCEPTED","APNS_ACCEPTED",id):new Result("UNKNOWN","APNS_MISSING_RECEIPT",null);
        }
        if (status==429 || status==500 || status==503) return new Result("RETRY","APNS_HTTP_"+status,null,Math.max(60,retryAfter(response)));
        String reason;
        try { reason=json.readTree(response.body()).path("reason").asText(); }
        catch (Exception malformed) { return new Result("BLOCKED","APNS_HTTP_"+status+"_INVALID_RESPONSE",null); }
        if (status==410 && "Unregistered".equals(reason))
            return new Result("INVALID_TOKEN","APNS_"+reason,null);
        if (status==400 && "BadDeviceToken".equals(reason)) return new Result("BLOCKED","APNS_BAD_DEVICE_TOKEN",null);
        if (status==400 && "TopicDisallowed".equals(reason)) return new Result("BLOCKED","APNS_TOPIC_DISALLOWED",null);
        if (status==400 && "DeviceTokenNotForTopic".equals(reason)) return new Result("BLOCKED","APNS_DEVICE_TOKEN_NOT_FOR_TOPIC",null);
        if (status==403 && "ExpiredProviderToken".equals(reason)) synchronized(this) {
            cache.apnsToken=null; cache.apnsExpiry=0;
        }
        // BadDeviceToken may mean a wrong sandbox/production environment. Topic/auth errors also preserve bindings.
        return new Result("BLOCKED","APNS_HTTP_"+status,null);
    }
    static int retryAfter(HttpResponse<?> response) {
        String value=response.headers().firstValue("Retry-After").orElse("");
        try { return (int)Math.max(0,Math.min(86400,Long.parseLong(value))); }
        catch (NumberFormatException ignored) {
            try { return (int)Math.max(0,Math.min(86400,Duration.between(Instant.now(),ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME)).getSeconds())); }
            catch (Exception invalid) { return 0; }
        }
    }
    static String message(String language) {
        return switch (ffdd.opsconsole.shared.i18n.InterfaceLanguages.baseCode(language)) {
            case "zh" -> "您有一条新通知，请打开 UVEL 查看。";
            case "vi" -> "Bạn có thông báo mới. Mở UVEL để xem.";
            case "id" -> "Anda memiliki notifikasi baru. Buka UVEL untuk melihatnya.";
            case "ms" -> "Anda mempunyai pemberitahuan baharu. Buka UVEL untuk melihatnya.";
            case "fil" -> "May bago kang abiso. Buksan ang UVEL para makita ito.";
            case "ru" -> "У вас новое уведомление. Откройте UVEL, чтобы прочитать его.";
            case "kk" -> "Жаңа хабарландыру бар. Оны көру үшін UVEL қолданбасын ашыңыз.";
            case "uz" -> "Yangi bildirishnomangiz bor. Uni ko‘rish uchun UVEL ilovasini oching.";
            default -> "You have a new notification. Open UVEL to view it.";
        };
    }

    static String supportReply(String language) {
        return switch (ffdd.opsconsole.shared.i18n.InterfaceLanguages.baseCode(language)) {
            case "zh" -> "客服有新回复";
            case "vi" -> "Bộ phận hỗ trợ đã trả lời";
            case "id" -> "Ada balasan baru dari dukungan";
            case "ms" -> "Khidmat pelanggan telah membalas";
            case "fil" -> "May bagong tugon ang suporta";
            case "ru" -> "Служба поддержки ответила";
            case "kk" -> "Қолдау қызметінен жаңа жауап келді";
            case "uz" -> "Yordam xizmatidan yangi javob bor";
            default -> "Support has replied";
        };
    }
    private static final class AuthFailure extends Exception {
        final Result result; AuthFailure(Result result) { this.result=result; }
    }
    /** Cancel oversized responses while receiving; the request timeout covers body completion. */
    static final class LimitedResponse implements HttpResponse.BodySubscriber<byte[]> {
        private final java.util.concurrent.CompletableFuture<byte[]> complete=new java.util.concurrent.CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        private java.util.concurrent.Flow.Subscription subscription;
        public java.util.concurrent.CompletionStage<byte[]> getBody() { return complete; }
        public void onSubscribe(java.util.concurrent.Flow.Subscription value) { subscription=value; value.request(Long.MAX_VALUE); }
        public void onNext(java.util.List<java.nio.ByteBuffer> buffers) {
            for (var buffer:buffers) {
                if (bytes.size()+buffer.remaining()>16384) { subscription.cancel(); complete.completeExceptionally(new java.io.IOException("PROVIDER_RESPONSE_TOO_LARGE")); return; }
                byte[] part=new byte[buffer.remaining()]; buffer.get(part); bytes.writeBytes(part);
            }
        }
        public void onError(Throwable error) { complete.completeExceptionally(error); }
        public void onComplete() { complete.complete(bytes.toByteArray()); }
    }
}
