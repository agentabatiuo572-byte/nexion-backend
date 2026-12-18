package ffdd.opsconsole.user.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.auth.application.AppUserAvatarImageService;
import ffdd.opsconsole.auth.application.AppUserAvatarImageService.AvatarFile;
import ffdd.opsconsole.auth.application.AppUserProfileService;
import ffdd.opsconsole.shared.idempotency.AdminIdempotencyService;
import ffdd.opsconsole.shared.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import ffdd.opsconsole.auth.application.AppPaymentPasswordService;
import ffdd.opsconsole.auth.application.AppUserRegistrationService;
import ffdd.opsconsole.content.mapper.SupportBindingMapper;
import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.shared.api.PageResult;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import ffdd.opsconsole.shared.config.VietnamBusinessPeriod;
import ffdd.opsconsole.shared.config.BusinessPeriodSql;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.i18n.InterfaceLanguages;
import ffdd.opsconsole.shared.security.AdminActorResolver;
import ffdd.opsconsole.shared.security.SupportedUserPhonePolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.security.SecureRandom;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(prefix = "nexion.robot", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RobotAccountService {
    private final ffdd.opsconsole.shared.admin.AdminIdentities adminIdentities;
    private static final Set<String> TAGS = Set.of("DEMO", "TRAINING", "TEST");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ACCOUNTS = """
            FROM nx_robot_account r
            JOIN nx_robot_wallet w ON w.user_id=r.id
            LEFT JOIN nx_robot_account s ON s.id=r.sponsor_id
            JOIN nx_admin a ON a.id=r.support_agent_id
            """;
    private static final String COLUMNS = """
            SELECT r.id,r.phone,r.previous_phone_masked,r.phone_changed_at,r.nickname,r.language,r.invite_code,r.avatar_url,
                   r.remark,r.tags,r.rank_code,r.rank_source,r.enabled,r.registered_at,r.f3_leg,
                   w.usdt,w.uvt,a.id AS advisor_id,a.nickname AS advisor_name,
                   s.id AS sponsor_id,s.nickname AS sponsor_name,
                   (SELECT c.conversation_no FROM nx_robot_conversation c WHERE c.user_id=r.id) AS conversation_no,
                   (SELECT COUNT(*) FROM nx_robot_account d WHERE d.sponsor_id=r.id) AS direct_count,
                   (SELECT COUNT(*) FROM nx_robot_device d WHERE d.user_id=r.id AND d.slot_state<>'STOPPED') AS device_count,
                   (SELECT MIN(o.purchase_day) FROM nx_robot_order o WHERE o.user_id=r.id) AS earliest_purchase,
                   (SELECT COUNT(*) FROM nx_robot_withdrawal z WHERE z.user_id=r.id AND z.status='REVIEWING') AS pending_payouts,
                   (SELECT COUNT(*) FROM nx_robot_ambassador_application aa WHERE aa.user_id=r.id AND aa.status='PENDING') AS pending_ambassadors
            """;

    private final JdbcTemplate db;
    private final Clock clock;
    private final PasswordEncoder passwords;
    private final FinanceSensitiveDataCipher secrets;
    private final ObjectMapper json;
    private final SupportBindingMapper support;
    private final AuditLogService audit;
    private final AppUserAvatarImageService avatarImages;
    private final ObjectStorageService objectStorage;
    private final AdminIdempotencyService commands;
    private final TransactionTemplate transaction;
    @org.springframework.beans.factory.annotation.Value("${nexion.robot.phase2-first-enabled:false}")
    private boolean phase2FirstEnabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ffdd.opsconsole.growth.application.RobotQuestSnapshots questSnapshots;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.growth.application.RobotQuestService> questService;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<ffdd.opsconsole.growth.application.RobotReferralRewardService> referralRewards;

    public record CreateAccount(String nickname, String language, String loginPassword, String paymentPin,
                                Long supportAgentId, Long sponsorUserId, List<String> tags,
                                String remark, OffsetDateTime registeredAt, String operationNote) {
        @Override public String toString() { return "CreateAccount[credentials redacted]"; }
    }

    public record ChangeProfile(String nickname, String language, List<String> tags, String remark,
                                OffsetDateTime registeredAt, String operationNote) {}

    public record ChangePasswords(String loginPassword, String paymentPin, String operationNote) {
        @Override public String toString() { return "ChangePasswords[credentials redacted]"; }
    }

    public record ChangeBalance(String asset, String direction, String amount, String operationNote) {}

    public record TeamStatus(String action, List<Long> userIds, Long rootUserId, String scope, String operationNote) {}

    public PageResult<Map<String, Object>> list(String keyword, String tag, String status, String rank,
                                                  Long supportAgentId, boolean phoneNotice, int pageNum, int pageSize) {
        checkPage(pageNum, pageSize);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            String text = required(keyword, 64);
            String literal = text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
            where.append("""
                     AND (r.nickname LIKE ? ESCAPE '!' OR CAST(r.id AS CHAR)=? OR r.phone=? OR r.invite_code=?)
                    """);
            params.add("%" + literal + "%");
            params.add(text.replaceFirst("^[uU]", ""));
            params.add(text.replaceFirst("^\\+84\\s*", "").replace(" ", "").replace("-", ""));
            params.add(text);
        }
        if (tag != null) {
            checkTags(List.of(tag));
            where.append(" AND JSON_CONTAINS(r.tags, JSON_QUOTE(?))");
            params.add(tag);
        }
        if (status != null) {
            where.append(" AND r.enabled=?");
            params.add(enabled(status, "ROBOT_STATUS_TARGET_INVALID"));
        }
        if (rank != null) {
            if (!rank.matches("V[0-8]")) throw new BizException(422, "VALIDATION_FAILED");
            where.append(" AND r.rank_code=?");
            params.add(rank);
        }
        if (supportAgentId != null) {
            where.append(" AND r.support_agent_id=?");
            params.add(supportAgentId);
        }
        if (phoneNotice) where.append(" AND r.phone_changed_at IS NOT NULL");
        long total = db.queryForObject("SELECT COUNT(*) " + ACCOUNTS + where, Long.class, params.toArray());
        params.add(pageSize);
        params.add((pageNum - 1L) * pageSize);
        List<Map<String, Object>> records = db.query(COLUMNS + ACCOUNTS + where + " ORDER BY r.id DESC LIMIT ? OFFSET ?",
                (row, index) -> profile(row, false), params.toArray());
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    public long phoneNoticeCount() {
        return db.queryForObject("SELECT COUNT(*) FROM nx_robot_account WHERE phone_changed_at IS NOT NULL", Long.class);
    }

    public Map<String, Object> readDetail(long userId) {
        var result = detail(userId, true);
        result.put("inventoryCount", db.queryForObject(
                "SELECT COUNT(*) FROM nx_robot_device WHERE user_id=? AND slot_state='INVENTORY'", Long.class, userId));
        return result;
    }

    public Map<String, Object> detail(long userId, boolean includeOtp) {
        Map<String, Object> result = requireRow(userId);
        result.put("slots", Map.of("used", slotUsage(userId).used(), "cap", RobotDeviceService.ACTIVE_SLOTS));
        if (includeOtp) {
            result.put("fixedOtp", fixedOtp(userId));
        }
        result.put("descendantCount", descendants(userId, 0).size() - 1L);
        return result;
    }

    public String avatarObjectKey(long userId) {
        var keys = db.query("SELECT avatar_url FROM nx_robot_account WHERE id=?", (row, index) -> row.getString(1), userId);
        return keys.isEmpty() ? null : keys.get(0);
    }

    public Map<String, Object> appProfile(long userId) {
        var profiles = db.query("SELECT nickname,language,avatar_url,avatar_changed_at,nickname_changed_at FROM nx_robot_account WHERE id=? AND enabled=1",
                (row, index) -> {
                    String key = row.getString("avatar_url");
                    Map<String, Object> profile = new LinkedHashMap<>();
                    profile.put("nickname", row.getString("nickname"));
                    profile.put("language", row.getString("language"));
                    profile.put("avatarUrl", key == null ? "" : avatarImages.issueRobotUrl(userId, key));
                    profile.put("avatarRevision", key == null ? "" : AppUserAvatarImageService.revision(key));
                    profile.put("profileChangeIntervalDays", AppUserProfileService.CHANGE_INTERVAL.toDays());
                    profile.put("nicknameChangeAvailableAt", phase2FirstEnabled ? AppUserProfileService.nextChangeAt(
                            row.getObject("nickname_changed_at", LocalDateTime.class)) : null);
                    profile.put("avatarChangeAvailableAt", AppUserProfileService.nextChangeAt(
                            row.getObject("avatar_changed_at", LocalDateTime.class)));
                    return profile;
                }, userId);
        return profiles.stream().findFirst().orElseThrow(RobotAccountService::unknown);
    }

    public String appLanguage(long userId) {
        return db.query("SELECT language FROM nx_robot_account WHERE id=? AND enabled=1",
                (row, index) -> row.getString(1), userId).stream().findFirst().orElseThrow(RobotAccountService::unknown);
    }

    public List<String> nicknameCandidates(long userId) {
        appLanguage(userId);
        return UserNicknames.candidates(6, nickname -> nicknameTaken(userId, nickname));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> updateOwnNickname(long userId, String key,
            AppUserProfileService.UpdateNicknameRequest request) {
        if (request == null || request.expectedNickname() == null || request.expectedNickname().isBlank()
                || !UserNicknames.isGenerated(request.nickname())) {
            throw new BizException(422, "USER_NICKNAME_NOT_CURATED");
        }
        String expected = request.expectedNickname().trim();
        String nickname = request.nickname().trim();
        String legacyScope = "APP:PROFILE:NICKNAME:ROBOT:" + userId;
        String hash = RobotAppOtpService.digest(expected + "|" + nickname);
        if (!phase2FirstEnabled) {
            return commands.execute(legacyScope, key, hash, Map.class, () -> {
                lockActiveAccount(userId);
                return changeNickname(userId, expected, nickname, key);
            });
        }
        if (key == null || key.isBlank()) throw new BizException(400, "IDEMPOTENCY_KEY_REQUIRED");
        String commandKey = key.trim();
        if (commandKey.length() > 128) throw new BizException(400, "IDEMPOTENCY_KEY_INVALID");
        var receipt = transaction.execute(status -> {
            lockActiveAccount(userId);
            var previous = db.query("""
                    SELECT LOWER(HEX(request_hash)),result_json,error_json FROM nx_robot_app_command
                    WHERE user_id=? AND scope='PROFILE_NICKNAME' AND command_key=?
                    """, (row, index) -> new NicknameReceipt(row.getString(1), row.getString(2), row.getString(3)),
                    userId, commandKey).stream().findFirst().orElse(null);
            if (previous != null) {
                if (!hash.equals(previous.hash())) throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
                return previous;
            }
            var legacy = commands.recoveryResult(legacyScope, commandKey, hash, Map.class);
            switch (legacy.status()) {
                case SUCCEEDED -> { return new NicknameReceipt(hash, encode(legacy.response()), null); }
                case NOT_FOUND -> { }
                case MISMATCH -> throw new BizException(409, "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
                case PROCESSING -> throw new BizException(409, "IDEMPOTENCY_REQUEST_IN_PROGRESS");
                default -> throw new BizException(409, "IDEMPOTENCY_RESULT_UNKNOWN");
            }
            String result = null;
            String error = null;
            try {
                result = encode(changeNickname(userId, expected, nickname, commandKey));
            } catch (BizException businessError) {
                error = encode(new NicknameRejection(businessError.getCode(), businessError.getMessage()));
            }
            db.update("""
                    INSERT INTO nx_robot_app_command(user_id,scope,command_key,request_hash,result_status,result_json,error_json)
                    VALUES (?,'PROFILE_NICKNAME',?,UNHEX(?),?,?,?)
                    """, userId, commandKey, hash, error == null ? "SUCCEEDED" : "REJECTED", result, error);
            return new NicknameReceipt(hash, result, error);
        });
        if (receipt.error() != null) {
            var rejection = decode(receipt.error(), NicknameRejection.class);
            throw new BizException(rejection.code(), rejection.message());
        }
        return decode(receipt.result(), Map.class);
    }

    private Map<String, Object> changeNickname(long userId, String expected, String nickname, String key) {
        var account = db.queryForObject("SELECT nickname,nickname_changed_at FROM nx_robot_account WHERE id=?",
                (row, index) -> new NicknameState(row.getString(1), row.getObject(2, LocalDateTime.class)), userId);
        String current = account.nickname();
        if (nickname.equals(current)) return Map.of("nickname", current, "status", "UNCHANGED");
        if (!expected.equals(current)) throw new BizException(409, "USER_PROFILE_VERSION_CONFLICT");
        if (phase2FirstEnabled && AppUserProfileService.nextChangeAt(account.changedAt()) != null) {
            throw new BizException(409, "USER_NICKNAME_CHANGE_TOO_SOON");
        }
        if (nicknameTaken(userId, nickname)) throw new BizException(409, "USER_NICKNAME_TAKEN");
        if (phase2FirstEnabled) {
            var now = LocalDateTime.now(clock);
            db.update("UPDATE nx_robot_account SET nickname=?,nickname_changed_at=? WHERE id=?", nickname, now, userId);
            db.update("""
                    INSERT INTO nx_robot_operation(user_id,actor,action,before_value,after_value,command_key,created_at)
                    VALUES (?,?,'PROFILE_SAVED',JSON_OBJECT('nickname',?),JSON_OBJECT('nickname',?),?,?)
                    """, userId, "user:" + userId, current, nickname, key, now);
            recordProfileTask(userId);
        } else {
            db.update("UPDATE nx_robot_account SET nickname=? WHERE id=?", nickname, userId);
        }
        return Map.of("nickname", nickname, "status", "UPDATED");
    }

    private record NicknameState(String nickname, LocalDateTime changedAt) {}
    private record NicknameReceipt(String hash, String result, String error) {}
    private record NicknameRejection(int code, String message) {}

    public BigDecimal appWalletBalanceUsdt(long userId) {
        return db.queryForObject("SELECT usdt FROM nx_robot_wallet WHERE user_id=?", BigDecimal.class, userId);
    }

    private boolean nicknameTaken(long userId, String nickname) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE nickname=? AND id<>?)
                """, Boolean.class, nickname, userId));
    }

    @Transactional
    public Map<String, Object> updateOwnLanguage(long userId, String effectiveLanguage) {
        lockActiveAccount(userId);
        db.update("UPDATE nx_robot_account SET language=? WHERE id=?", effectiveLanguage, userId);
        return Map.of("language", effectiveLanguage, "status", "UPDATED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> changeAvatar(long userId, AvatarFile avatar, String note, String commandKey) {
        note = optional(note, 200);
        lockAccount(userId);
        var saved = storeAvatar(userId, avatar, note, commandKey, false);
        return Map.of("avatarUrl", saved.get("avatarUrl"));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> changeOwnAvatar(long userId, String commandKey, AvatarFile avatar) {
        return commands.executeRetained("APP:PROFILE:AVATAR:ROBOT:" + userId, commandKey, avatar.sha256(), Map.class, () -> {
            lockActiveAccount(userId);
            LocalDateTime lastChange = db.queryForObject("SELECT avatar_changed_at FROM nx_robot_account WHERE id=?",
                    LocalDateTime.class, userId);
            if (AppUserProfileService.nextChangeAt(lastChange) != null) {
                throw new BizException(409, "USER_AVATAR_CHANGE_TOO_SOON");
            }
            return storeAvatar(userId, avatar, null, commandKey, true);
        });
    }

    private Map<String, Object> storeAvatar(long userId, AvatarFile avatar, String note, String commandKey, boolean self) {
        String previous = avatarObjectKey(userId);
        String key = "robots/" + userId + "/avatar/" + UUID.randomUUID().toString().replace("-", "") + avatar.extension();
        String url = avatarImages.issueRobotUrl(userId, key);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) objectStorage.removeQuietly(key);
                else if (status == STATUS_COMMITTED && AppUserAvatarImageService.ownedRobotAvatarKey(userId, previous)) {
                    objectStorage.removeQuietly(previous);
                }
            }
        });
        objectStorage.put(key, avatar.contentType(), new ByteArrayInputStream(avatar.bytes()), avatar.bytes().length);
        db.update("UPDATE nx_robot_account SET avatar_url=?,avatar_changed_at=? WHERE id=?",
                key, LocalDateTime.now(clock), userId);
        Map<String, Object> before = Map.of("hasAvatar", previous != null);
        Map<String, Object> after = Map.of("contentType", avatar.contentType(), "sizeBytes", avatar.bytes().length);
        if (self) recordAs("USER", "user:" + userId, userId, "AVATAR", before, after, note, commandKey);
        else record(userId, "AVATAR", before, after, note, commandKey);
        return Map.of("avatarUrl", url, "avatarRevision", AppUserAvatarImageService.revision(key), "status", "UPDATED");
    }

    public String fixedOtp(long userId) {
        List<String> rows = db.query("SELECT CONCAT(invite_code,':',otp_ciphertext) FROM nx_robot_account WHERE id=?",
                (rs, index) -> rs.getString(1), userId);
        if (rows.isEmpty()) throw unknown();
        String sealed = rows.get(0);
        int separator = sealed.indexOf(':');
        return secrets.decrypt(sealed.substring(separator + 1), "robot-otp:" + sealed.substring(0, separator));
    }

    private void recordProfileTask(long userId) {
        if (questService != null) questService.ifAvailable(service -> service.dayOneFact(userId,
                ffdd.opsconsole.growth.application.H3DayOneBusinessFactContract.PROFILE_SAVED.eventType(), "profile"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> create(CreateAccount request, String key) {
        String nickname = required(request.nickname(), 64);
        String language = language(request.language());
        checkLoginPassword(request.loginPassword(), null);
        AppPaymentPasswordService.requireNew(request.paymentPin(), request.paymentPin());
        requireAdvisor(request.supportAgentId());
        LocalDateTime at = registrationTime(request.registeredAt());
        List<String> tags = checkTags(request.tags());
        String remark = optional(request.remark(), 200);
        String note = optional(request.operationNote(), 200);
        lockTopology();
        requireSponsor(request.sponsorUserId());
        String phone = nextPhone(lockPhoneAllocation());
        String invite = "NR" + UUID.randomUUID().toString().replace("-", "").substring(0, 18).toUpperCase(Locale.ROOT);
        String otp = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        String ciphertext = secrets.encrypt(otp, "robot-otp:" + invite);
        var holder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        var actualRegistration = LocalDateTime.now(clock);
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO nx_robot_account
                      (phone,nickname,language,login_password_hash,payment_pin_hash,otp_ciphertext,invite_code,
                       support_agent_id,sponsor_id,tags,remark,registered_at,actual_created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, phone);
            statement.setString(2, nickname);
            statement.setString(3, language);
            statement.setString(4, passwords.encode(request.loginPassword()));
            statement.setString(5, passwords.encode(request.paymentPin()));
            statement.setString(6, ciphertext);
            statement.setString(7, invite);
            statement.setLong(8, request.supportAgentId());
            statement.setObject(9, request.sponsorUserId());
            statement.setString(10, encode(tags));
            statement.setString(11, remark);
            statement.setTimestamp(12, Timestamp.valueOf(at));
            statement.setTimestamp(13, Timestamp.valueOf(actualRegistration));
            return statement;
        }, holder);
        long userId = holder.getKey().longValue();
        if (db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_user WHERE id=?)", Boolean.class, userId)) {
            throw new IllegalStateException("Robot number overlaps a real account");
        }
        db.update("INSERT INTO nx_robot_wallet(user_id) VALUES (?)", userId);
        if (questSnapshots != null) questSnapshots.captureRegistration(userId, request.sponsorUserId(), actualRegistration);
        referralRewards.ifAvailable(rewards -> rewards.captureRegistration(userId, actualRegistration));
        db.update("INSERT INTO nx_robot_status_history(user_id,enabled,changed_at) VALUES (?,1,?)", userId,
                Timestamp.valueOf(at));
        record(userId, "CREATE", null, Map.of("nickname", nickname, "language", language), note, key);
        return detail(userId, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> changeProfile(long userId, ChangeProfile request, String key) {
        String note = optional(request.operationNote(), 200);
        lockAccount(userId);
        Map<String, Object> before = requireRow(userId);
        String nickname = request.nickname() == null ? (String) before.get("nickname") : required(request.nickname(), 64);
        String language = request.language() == null ? (String) before.get("language") : language(request.language());
        Object tags = request.tags() == null ? before.get("tags") : checkTags(request.tags());
        String remark = request.remark() == null ? (String) before.get("remark") : optional(request.remark(), 200);
        LocalDateTime at = request.registeredAt() == null
                ? LocalDateTime.ofInstant(OffsetDateTime.parse((String) before.get("registeredAt")).toInstant(), clock.getZone())
                : registrationTime(request.registeredAt());
        if (request.registeredAt() != null) {
            java.time.LocalDate firstPurchase = db.queryForObject(
                    "SELECT MIN(purchase_day) FROM nx_robot_order WHERE user_id=?", java.time.LocalDate.class, userId);
            if (firstPurchase != null && firstPurchase.isBefore(VietnamBusinessPeriod.dateAt(at.atZone(clock.getZone()).toInstant()))) {
                throw new BizException(422, "ROBOT_REGISTERED_AFTER_PURCHASE");
            }
        }

        db.update("UPDATE nx_robot_account SET nickname=?,language=?,tags=?,remark=?,registered_at=? WHERE id=?",
                nickname, language, encode(tags), remark, Timestamp.valueOf(at), userId);
        Map<String, Object> after = detail(userId, false);
        record(userId, "PROFILE", profileAudit(before), profileAudit(after), note, key);
        return after;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Boolean> changePasswords(long userId, ChangePasswords request, String key) {
        String note = optional(request.operationNote(), 200);
        lockAccount(userId);
        if (request.loginPassword() == null && request.paymentPin() == null) throw new BizException(422, "VALIDATION_FAILED");
        if (request.loginPassword() != null) {
            String phone = db.queryForObject("SELECT phone FROM nx_robot_account WHERE id=?", String.class, userId);
            checkLoginPassword(request.loginPassword(), phone);
            db.update("UPDATE nx_robot_account SET login_password_hash=? WHERE id=?",
                    passwords.encode(request.loginPassword()), userId);
            revokeActiveSessions(userId);
        }
        if (request.paymentPin() != null) {
            AppPaymentPasswordService.requireNew(request.paymentPin(), request.paymentPin());
            db.update("UPDATE nx_robot_account SET payment_pin_hash=? WHERE id=?",
                    passwords.encode(request.paymentPin()), userId);
        }
        var outcome = Map.of("loginPasswordReset", request.loginPassword() != null,
                "paymentPinReset", request.paymentPin() != null);
        record(userId, "PASSWORDS", null, outcome, note, key);
        return outcome;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, String> reassignPhone(long userId, String note, String key) {
        note = optional(note, 200);
        int last = lockPhoneAllocation();
        lockAccount(userId);
        String previous = db.queryForObject("SELECT phone FROM nx_robot_account WHERE id=?", String.class, userId);
        String phone = nextPhone(last);
        db.update("UPDATE nx_robot_account SET phone=?,previous_phone_masked=NULL,phone_changed_at=NULL WHERE id=?", phone, userId);
        clearPhoneChallenges(userId);
        record(userId, "PHONE_REASSIGN", maskedPhone(previous), maskedPhone(phone), note, key);
        return Map.of("phoneFull", phone);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void yieldPhoneToVerifiedOwner(String country, String rawPhone) {
        String number = SupportedUserPhonePolicy.displayNumber(country, rawPhone);
        if (number == null || !number.startsWith("+84 ")) return;
        String old = number.substring(4);
        int last = lockPhoneAllocation();
        var matching = db.query("SELECT id FROM nx_robot_account WHERE phone=? FOR UPDATE", (rs, index) -> rs.getLong(1), old);
        if (matching.isEmpty()) return;
        long userId = matching.get(0);
        String next = allocatePhone(last);
        String masked = maskedPhone(old);
        db.update("UPDATE nx_robot_account SET phone=?,previous_phone_masked=?,phone_changed_at=? WHERE id=?",
                next, masked, LocalDateTime.now(clock), userId);
        clearPhoneChallenges(userId);
        recordAs("SYSTEM", "SYSTEM", userId, "PHONE_AUTO_CHANGED", masked, maskedPhone(next), null, null);
    }

    private static String maskedPhone(String phone) {
        return phone == null ? null : phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    @Transactional
    public Map<String, Object> acknowledgePhoneNotice(long userId, boolean includeOtp) {
        lockAccount(userId);
        if (db.update("""
                UPDATE nx_robot_account SET previous_phone_masked=NULL,phone_changed_at=NULL
                WHERE id=? AND phone_changed_at IS NOT NULL
                """, userId) == 1) record(userId, "PHONE_NOTICE_ACK", null, null, null, null);
        return detail(userId, includeOtp);
    }

    private void clearPhoneChallenges(long userId) {
        db.update("DELETE FROM nx_robot_otp_challenge WHERE user_id=?", userId);
        db.update("DELETE FROM nx_robot_auth_guard WHERE user_id=?", userId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> changeAdvisor(long userId, Long agentId, String note, String key) {
        note = optional(note, 200);
        requireAdvisor(agentId);
        lockAccount(userId);
        Object before = requireRow(userId).get("supportAgent");
        db.update("""
                UPDATE nx_robot_account SET support_assignment_version=support_assignment_version+(support_agent_id<>?),
                    support_agent_id=? WHERE id=?
                """, agentId, agentId, userId);
        Map<String, Object> result = detail(userId, false);
        record(userId, "SUPPORT_AGENT", before, result.get("supportAgent"), note, key);
        return result;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> changeSponsor(long userId, Long sponsorId, String note, String key) {
        note = optional(note, 200);
        lockTopology();
        lockAccount(userId);
        requireSponsor(sponsorId);
        if (sponsorId != null && descendants(userId, 0).stream().anyMatch(row -> row.userId() == sponsorId)) {
            throw new BizException(422, "ROBOT_SPONSOR_CYCLE");
        }
        Object before = requireRow(userId).get("sponsor");
        Long existing = db.queryForObject("SELECT sponsor_id FROM nx_robot_account WHERE id=?", Long.class, userId);
        if (!java.util.Objects.equals(existing, sponsorId)) {
            db.update("UPDATE nx_robot_account SET sponsor_id=?,f3_leg=NULL WHERE id=?", sponsorId, userId);
        }
        Map<String, Object> result = detail(userId, false);
        record(userId, "SPONSOR", before, result.get("sponsor"), note, key);
        return result;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> assignLeg(long ownerId, long memberId, String leg, String note, String key) {
        note = optional(note, 200);
        if (!"A".equals(leg) && !"B".equals(leg)) throw new BizException(422, "VALIDATION_FAILED");
        lockTopology();
        lockAccount(ownerId);
        lockAccount(memberId);
        List<String> rows = db.query("SELECT f3_leg FROM nx_robot_account WHERE id=? AND sponsor_id=?",
                (rs, index) -> rs.getString(1), memberId, ownerId);
        if (rows.isEmpty()) throw new BizException(422, "BINARY_MEMBER_NOT_OWNER_L1");
        if (rows.get(0) != null) throw new BizException(409, "ROBOT_F3_LEG_ASSIGNED");
        db.update("UPDATE nx_robot_account SET f3_leg=? WHERE id=?", leg, memberId);
        var result = Map.<String, Object>of("memberUserId", Long.toString(memberId), "leg", leg);
        record(ownerId, "F3_LEG", null, result, note, key);
        return result;
    }

    public Map<String, Object> team(long userId) {
        Map<String, Object> current = requireRow(userId);
        List<Map<String, Object>> directs = db.query("""
                SELECT id,nickname,rank_code,f3_leg,enabled FROM nx_robot_account WHERE sponsor_id=? ORDER BY id
                """, (rs, index) -> {
            Map<String, Object> row = reference(rs.getLong(1), rs.getString(2));
            row.put("rank", rs.getString(3));
            row.put("f3Leg", rs.getString(4));
            row.put("status", status(rs.getBoolean(5)));
            return row;
        }, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        List<TeamNode> team = descendants(userId, 0);
        result.put("sponsor", current.get("sponsor"));
        result.put("directs", directs);
        result.put("descendantCount", team.size() - 1L);
        result.put("disabledDescendantCount", team.stream().filter(node -> node.level() > 0 && !node.enabled()).count());
        return result;
    }

    public Map<String, Object> teamTree(long userId, int depth) {
        if (depth < 1 || depth > 7) throw new BizException(422, "VALIDATION_FAILED");
        requireRow(userId);
        return Map.of("nodes", descendants(userId, depth).stream().map(node -> {
            Map<String, Object> result = reference(node.userId(), node.nickname());
            result.put("rank", node.rank());
            result.put("level", node.level());
            result.put("parentUserId", node.parent() == null ? null : Long.toString(node.parent()));
            result.put("status", status(node.enabled()));
            return result;
        }).toList());
    }

    public Map<String, Object> statusPreview(TeamStatus request) {
        boolean next = statusAction(request.action());
        List<TeamNode> nodes = selected(request);
        return Map.of("targets", nodes.stream().filter(node -> node.enabled() != next).map(TeamNode::ref).toList(),
                "alreadyInState", nodes.stream().filter(node -> node.enabled() == next).map(TeamNode::ref).toList());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> changeStatus(TeamStatus request, String key) {
        String note = optional(request.operationNote(), 200);
        boolean next = statusAction(request.action());
        lockTopology();
        List<TeamNode> nodes = selected(request);
        List<Map<String, Object>> succeeded = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (TeamNode node : nodes) {
            var ref = node.ref();
            if (node.enabled() == next) {
                ref.put("reason", "ALREADY_IN_STATE");
                skipped.add(ref);
                continue;
            }
            db.update("UPDATE nx_robot_account SET enabled=? WHERE id=?", next, node.userId());
            if (!next) revokeActiveSessions(node.userId());
            db.update("INSERT INTO nx_robot_status_history(user_id,enabled,changed_at) VALUES (?,?,?)",
                    node.userId(), next, Timestamp.valueOf(LocalDateTime.now(clock)));
            record(node.userId(), "STATUS", Map.of("status", status(node.enabled())),
                    Map.of("status", status(next)), note, key);
            succeeded.add(ref);
        }
        return Map.of("succeeded", succeeded, "skipped", skipped, "failed", List.of());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> revokeSessions(long userId, String note, String key) {
        note = optional(note, 200);
        lockAccount(userId);
        int count = revokeActiveSessions(userId);
        var result = Map.of("revokedSessions", count);
        record(userId, "SESSIONS_REVOKE", null, result, note, key);
        return result;
    }

    private int revokeActiveSessions(long userId) {
        return db.update("UPDATE nx_robot_session SET revoked=1 WHERE user_id=? AND revoked=0", userId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, String> changeBalance(long userId, ChangeBalance request, String key) {
        String note = optional(request.operationNote(), 200);
        String asset = asset(request.asset());
        BigDecimal amount = amount(request.amount());
        lockAccount(userId);
        Map<String, Object> wallet = lockedWallet(userId);
        BigDecimal before = (BigDecimal) wallet.get(asset);
        BigDecimal after = switch (request.direction() == null ? "" : request.direction()) {
            case "INCREASE" -> before.add(positive(amount));
            case "DECREASE" -> before.subtract(positive(amount));
            case "SET" -> amount;
            default -> throw new BizException(422, "ROBOT_AMOUNT_INVALID");
        };
        if (after.signum() < 0) throw new BizException(409, "ROBOT_BALANCE_INSUFFICIENT");
        BigDecimal delta = after.subtract(before);
        if (delta.signum() != 0) {
            writeBalance(userId, asset, delta, after, "other", "RB-" + UUID.randomUUID());
        }
        wallet.put(asset, after);
        record(userId, "BALANCE", Map.of("asset", asset, "amount", decimal(before)),
                Map.of("asset", asset, "amount", decimal(after), "direction", request.direction()), note, key);
        return Map.of("usdt", decimal((BigDecimal) wallet.get("USDT")), "uvt", decimal((BigDecimal) wallet.get("UVT")));
    }

    void returnWithdrawal(long userId, String withdrawalNo, BigDecimal usdt, BigDecimal uvt) {
        credit(userId, usdt, uvt, "withdrawal", withdrawalNo + ":R");
    }

    /** Called in the business transaction with the robot account already locked. */
    public void credit(long userId, BigDecimal usdt, BigDecimal uvt, String category, String reference) {
        Map<String, Object> wallet = lockedWallet(userId);
        if (usdt.signum() > 0) {
            creditAsset(userId, "USDT", usdt, (BigDecimal) wallet.get("USDT"), category, reference);
        }
        if (uvt.signum() > 0) {
            creditAsset(userId, "UVT", uvt, (BigDecimal) wallet.get("UVT"), category, reference);
        }
    }

    private void creditAsset(long userId, String asset, BigDecimal amount, BigDecimal balance,
                             String category, String reference) {
        BigDecimal after = balance.add(amount);
        writeBalance(userId, asset, amount, after, category, reference + ":" + asset);
        if (!Set.of("earnings", "commission", "rank", "binary", "leadership").contains(category)) return;
        var owed = db.queryForObject("""
                SELECT COALESCE(MAX(amount),0) FROM nx_robot_clawback_due WHERE user_id=? AND asset=?
                """, BigDecimal.class, userId, asset);
        BigDecimal recovered = owed.min(amount);
        if (recovered.signum() == 0) return;
        var balances = db.query("""
                SELECT id,remaining FROM nx_robot_clawback_item WHERE user_id=? AND asset=? AND remaining>0 ORDER BY id
                """, (rs, index) -> Map.entry(rs.getLong(1), rs.getBigDecimal(2)), userId, asset);
        BigDecimal tracked = balances.stream().map(Map.Entry::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal toApply = recovered.subtract(owed.subtract(tracked).max(BigDecimal.ZERO));
        for (var debt : balances) {
            if (toApply.signum() <= 0) break;
            BigDecimal applied = debt.getValue().min(toApply);
            db.update("UPDATE nx_robot_clawback_item SET remaining=remaining-? WHERE id=?", applied, debt.getKey());
            toApply = toApply.subtract(applied);
        }
        db.update("UPDATE nx_robot_clawback_due SET amount=amount-? WHERE user_id=? AND asset=?", recovered, userId, asset);
        writeBalance(userId, asset, recovered.negate(), after.subtract(recovered), "clawback", reference + ":RECOVERY:" + asset);
    }

    void reserveWithdrawal(long userId, String no, BigDecimal usdt, BigDecimal uvt) {
        Map<String, Object> wallet = lockedWallet(userId);
        BigDecimal usdAfter = ((BigDecimal) wallet.get("USDT")).subtract(usdt);
        BigDecimal uvtAfter = ((BigDecimal) wallet.get("UVT")).subtract(uvt);
        if (usdAfter.signum() < 0 || uvtAfter.signum() < 0) throw new BizException(409, "ROBOT_BALANCE_INSUFFICIENT");
        writeBalance(userId, "USDT", usdt.negate(), usdAfter, "withdrawal", no + ":W:USDT");
        if (uvt.signum() > 0) writeBalance(userId, "UVT", uvt.negate(), uvtAfter, "withdrawal", no + ":W:UVT");
    }

    BigDecimal debitPurchase(long userId, String orderNo, BigDecimal amount) {
        return debitPurchase(userId, orderNo, amount, "ORDER_WALLET_INSUFFICIENT");
    }

    BigDecimal debitPurchase(long userId, String orderNo, BigDecimal amount, String insufficientMessage) {
        BigDecimal after = ((BigDecimal) lockedWallet(userId).get("USDT")).subtract(amount);
        if (after.signum() < 0) throw new BizException(409, insufficientMessage);
        writeBalance(userId, "USDT", amount.negate(), after, "purchase", orderNo + ":PAY");
        return after;
    }

    void reverseCommission(long userId, String orderNo, BigDecimal usdt, BigDecimal uvt) {
        var wallet = lockedWallet(userId);
        reverseAsset(userId, "USDT", usdt, (BigDecimal) wallet.get("USDT"), orderNo);
        reverseAsset(userId, "UVT", uvt, (BigDecimal) wallet.get("UVT"), orderNo);
    }

    private void reverseAsset(long userId, String asset, BigDecimal amount, BigDecimal balance, String orderNo) {
        BigDecimal recoverable = amount.min(balance);
        if (recoverable.signum() > 0) writeBalance(userId, asset, recoverable.negate(), balance.subtract(recoverable),
                "clawback", orderNo + ":COMMISSION:" + asset);
        BigDecimal unpaid = amount.subtract(recoverable);
        if (unpaid.signum() > 0) {
            db.update("""
                    INSERT INTO nx_robot_clawback_item(user_id,asset,reference_no,remaining) VALUES (?,?,?,?)
                    """, userId, asset, orderNo, unpaid);
            db.update("""
                    INSERT INTO nx_robot_clawback_due(user_id,asset,amount) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE amount=amount+?
                    """, userId, asset, unpaid, unpaid);
        }
    }

    private void writeBalance(long userId, String asset, BigDecimal delta, BigDecimal after, String category, String billNo) {
        if (after.precision() - after.scale() > 16) throw new BizException(422, "ROBOT_AMOUNT_INVALID");
        String column = "USDT".equals(asset) ? "usdt" : "uvt";
        db.update("UPDATE nx_robot_wallet SET " + column + "=? WHERE user_id=?", after, userId);
        db.update("""
                INSERT INTO nx_robot_wallet_entry(bill_no,user_id,asset,amount,balance_after,category)
                VALUES (?,?,?,?,?,?)
                """, billNo, userId, asset, delta, after, category);
    }

    static final String VISIBLE_BILLS = """
            WITH visible AS (
              SELECT id sort_id,0 sort_part,CAST(id AS CHAR) id,bill_no,user_id,asset,amount,balance_after,category,created_at,
                     'SUCCESS' bill_status
              FROM nx_robot_wallet_entry WHERE user_id=?
              UNION ALL
              SELECT r.hold_cursor_anchor,a.part,CONCAT('HOLD:',r.settlement_no,':',a.asset),
                     CONCAT('HOLD:',r.settlement_no,':',a.asset),r.invited_id,a.asset,
                     IF(a.part=1,r.usdt,r.uvt),IF(a.part=1,r.hold_usdt_balance,r.hold_uvt_balance),
                     'REGISTRATION_GIFT_HOLD',r.settled_at,'PENDING'
              FROM nx_robot_referral_reward r JOIN (SELECT 'USDT' asset,1 part UNION ALL SELECT 'UVT',2) a
              WHERE r.invited_id=? AND r.leg='NEWCOMER' AND r.beneficiary_id=r.invited_id AND r.status='HELD'
                AND r.hold_cursor_anchor IS NOT NULL AND IF(a.part=1,r.usdt,r.uvt)>0
            )
            """;
    private static final String APP_BILL_SELECT = """
            SELECT e.*, (SELECT CONCAT(p.course_id,'@',p.course_version) FROM nx_robot_learning_progress p
                         WHERE p.reward_bill_no=e.bill_no AND p.user_id=e.user_id) public_reference
            FROM visible e
            """;

    public PageResult<Map<String, Object>> bills(long userId, String asset, int pageNum, int pageSize) {
        checkPage(pageNum, pageSize);
        requireRow(userId);
        String where = "";
        List<Object> params = new ArrayList<>(List.of(userId, userId));
        if (asset != null) {
            where = " WHERE asset=?";
            params.add(asset(asset));
        }
        long total = db.queryForObject(VISIBLE_BILLS + "SELECT COUNT(*) FROM visible" + where, Long.class, params.toArray());
        params.add(pageSize);
        params.add((pageNum - 1L) * pageSize);
        var records = db.query(VISIBLE_BILLS + """
                SELECT bill_no,created_at,category,asset,amount,balance_after,bill_status FROM visible
                """ + where + " ORDER BY sort_id DESC,sort_part DESC LIMIT ? OFFSET ?", (rs, index) -> Map.<String, Object>of(
                "billNo", rs.getString(1), "at", at(rs.getTimestamp(2)), "category", rs.getString(3),
                "asset", rs.getString(4), "amount", decimal(rs.getBigDecimal(5)),
                "balanceAfter", decimal(rs.getBigDecimal(6)), "status", rs.getString(7)), params.toArray());
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> appBills(long userId, int page, int pageSize, String assetFilter, String direction,
                                        String category, String cursor) {
        if (page < 1 || pageSize < 1 || pageSize > 100) throw new BizException(400, "WALLET_BILLS_PAGE_INVALID");
        String filter = " WHERE 1=1";
        List<Object> values = new ArrayList<>(List.of(userId, userId));
        if (assetFilter != null) {
            if (!Set.of("USDT", "UVT").contains(assetFilter)) throw new BizException(400, "WALLET_BILLS_FILTER_INVALID");
            filter += " AND asset=?";
            values.add(assetFilter);
        }
        if (direction != null) filter += switch (direction) {
            case "IN" -> " AND amount>0";
            case "OUT" -> " AND amount<0";
            default -> throw new BizException(400, "WALLET_BILLS_FILTER_INVALID");
        };
        if (category != null) {
            if (!"REWARD".equals(category)) throw new BizException(400, "WALLET_BILLS_FILTER_INVALID");
            filter += " AND category IN ('earnings','commission','promotion','binary','DAILY_CHECK_IN','DAILY_MILESTONE','EARNING_MILESTONE','QUEST_REWARD','LEARNING_REWARD','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD')";
        }
        long total = db.queryForObject(VISIBLE_BILLS + "SELECT COUNT(*) FROM visible" + filter, Long.class, values.toArray());
        if (cursor != null && !"start".equals(cursor)) {
            filter += " AND (sort_id<? OR (sort_id=? AND sort_part<?))";
            long anchor;
            int part = 0;
            if (cursor.matches("[1-9][0-9]{0,17}")) {
                anchor = Long.parseLong(cursor);
            } else if (cursor.matches("HOLD:REF-[A-F0-9]{24}:(USDT|UVT)")) {
                part = cursor.endsWith(":USDT") ? 1 : 2;
                var hold = db.query("""
                        SELECT hold_cursor_anchor FROM nx_robot_referral_reward
                        WHERE invited_id=? AND settlement_no=? AND leg='NEWCOMER' AND hold_cursor_anchor IS NOT NULL
                        """, (r, index) -> r.getLong(1), userId, cursor.substring(5, 33));
                if (hold.isEmpty()) throw new BizException(400, "WALLET_BILLS_CURSOR_INVALID");
                anchor = hold.get(0);
            } else {
                throw new BizException(400, "WALLET_BILLS_CURSOR_INVALID");
            }
            values.add(anchor);
            values.add(anchor);
            values.add(part);
        }
        values.add(pageSize + 1);
        values.add(cursor == null ? (page - 1L) * pageSize : 0L);
        var entries = db.query(VISIBLE_BILLS + APP_BILL_SELECT + filter + " ORDER BY sort_id DESC,sort_part DESC LIMIT ? OFFSET ?",
                this::appBill, values.toArray());
        boolean hasMore = entries.size() > pageSize;
        var bills = hasMore ? entries.subList(0, pageSize) : entries;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "server");
        result.put("sourceEnvironment", "PRODUCTION");
        result.put("bills", bills);
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("total", total);
        result.put("nextPage", hasMore ? page + 1 : null);
        result.put("nextCursor", cursor != null && hasMore ? bills.get(bills.size() - 1).get("id") : null);
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> appBillSummary(long userId) {
        var at = clock.instant();
        var calendar = BusinessCalendar.legacy();
        var today = calendar.dateAt(at);
        var month = YearMonth.from(today);
        var summary = db.queryForMap(VISIBLE_BILLS + """
                SELECT COALESCE(SUM(CASE WHEN bill_status='SUCCESS' AND category IN ('earnings','commission','binary','DAILY_MILESTONE','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD') AND asset='USDT' THEN amount END),0) usd,
                    COALESCE(SUM(CASE WHEN bill_status='SUCCESS' AND category IN ('earnings','commission','DAILY_CHECK_IN','DAILY_MILESTONE','EARNING_MILESTONE','QUEST_REWARD','LEARNING_REWARD','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD') AND asset='UVT' THEN amount END),0) uvt,
                    COALESCE(SUM(CASE WHEN (? OR category IN ('earnings','commission')) AND asset='UVT'
                        AND created_at>=? AND created_at<? THEN amount END),0) today_uvt,
                    MAX(CASE WHEN bill_status='SUCCESS' AND category IN ('earnings','commission','binary','DAILY_CHECK_IN','DAILY_MILESTONE','EARNING_MILESTONE','QUEST_REWARD','LEARNING_REWARD','REFERRAL_REWARD','WHEEL_REWARD','EVENT_REWARD') THEN created_at END) latest,
                    COALESCE(SUM(CASE WHEN bill_status='PENDING' AND asset='UVT' THEN amount END),0) pending_uvt,
                    COUNT(CASE WHEN created_at>=? AND created_at<? THEN 1 END) month_total
                FROM visible
                """, userId, userId, phase2FirstEnabled, calendar.storageStart(today), calendar.storageStart(today.plusDays(1)),
                calendar.storageStart(month), calendar.storageStart(month.plusMonths(1)));
        var recent = db.query(VISIBLE_BILLS + APP_BILL_SELECT + " WHERE asset='UVT' ORDER BY sort_id DESC,sort_part DESC LIMIT 10",
                this::appBill, userId, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "server");
        result.put("sourceEnvironment", "PRODUCTION");
        result.put("asOf", at.toString());
        result.put("timeZone", calendar.zoneAt(at).getId());
        result.put("rewardsUsdt", summary.get("usd"));
        result.put("rewardsNex", summary.get("uvt"));
        result.put("settledRewardsNex", summary.get("uvt"));
        result.put("todayNexEarn", summary.get("today_uvt"));
        result.put("pendingNex", summary.get("pending_uvt"));
        result.put("monthBillCount", summary.get("month_total"));
        Object latest = summary.get("latest");
        result.put("latestRewardAt", latest instanceof LocalDateTime dateTime ? at(Timestamp.valueOf(dateTime))
                : latest == null ? null : at((Timestamp) latest));
        result.put("recentNexBills", recent);
        return result;
    }

    private Map<String, Object> appBill(ResultSet rs, int index) throws SQLException {
        BigDecimal amount = rs.getBigDecimal("amount");
        boolean incoming = amount.signum() > 0;
        String type = switch (rs.getString("category")) {
            case "withdrawal" -> incoming ? "WITHDRAWAL_REFUND" : "WITHDRAWAL";
            case "earnings" -> "DEVICE_EARNING";
            case "commission" -> "DEVICE_REFERRAL";
            case "binary" -> "TEAM_COMMISSION";
            case "promotion" -> "PROMOTION_REWARD";
            case "purchase" -> "PRODUCT_PURCHASE";
            case "refund" -> "BALANCE_REFUND";
            case "clawback" -> "COMMISSION_CLAWBACK";
            case "EXCHANGE_SWAP", "DAILY_CHECK_IN", "DAILY_MILESTONE", "EARNING_MILESTONE", "QUEST_REWARD", "LEARNING_REWARD", "REFERRAL_REWARD", "REGISTRATION_GIFT_HOLD", "WHEEL_REWARD", "EVENT_REWARD" -> rs.getString("category");
            default -> "ADMIN_BALANCE_ADJUSTMENT";
        };
        String category = switch (rs.getString("category")) {
            case "withdrawal" -> "withdraw";
            case "earnings" -> "earn";
            case "commission", "binary" -> "refer";
            case "promotion" -> "bonus";
            case "purchase" -> "purchase";
            case "refund" -> "refund";
            case "clawback" -> "clawback";
            case "EXCHANGE_SWAP" -> "swap";
            case "DAILY_CHECK_IN", "LEARNING_REWARD", "REFERRAL_REWARD", "WHEEL_REWARD", "EVENT_REWARD" -> "bonus";
            case "DAILY_MILESTONE", "EARNING_MILESTONE", "QUEST_REWARD" -> "achievement";
            default -> "other";
        };
        var bill = new LinkedHashMap<String, Object>(Map.of("id", rs.getString("id"), "bizNo", rs.getString("bill_no"), "bizType", type,
                "asset", rs.getString("asset"), "direction", incoming ? "IN" : "OUT", "amount", decimal(amount.abs()),
                "balanceAfter", decimal(rs.getBigDecimal("balance_after")), "status", rs.getString("bill_status"), "category", category,
                "createdAt", at(rs.getTimestamp("created_at"))));
        String reference = rs.getString("public_reference");
        if (reference != null) bill.put("publicReference", reference);
        if ("REFERRAL_REWARD".equals(type)) {
            bill.put("presentationCode", rs.getString("bill_no").contains(":NEWCOMER:") ? "newcomerReward" : "inviterReward");
        }
        if ("REGISTRATION_GIFT_HOLD".equals(type)) {
            bill.put("presentationCode", "newcomerReward");
            bill.put("holdState", "FROZEN");
        }
        return bill;
    }

    public PageResult<Map<String, Object>> logs(long userId, int pageNum, int pageSize) {
        checkPage(pageNum, pageSize);
        requireRow(userId);
        long total = db.queryForObject("SELECT COUNT(*) FROM nx_robot_operation WHERE user_id=?", Long.class, userId);
        var directory = adminIdentities.load();
        var records = db.query("""
                SELECT l.created_at,l.actor,l.action,l.before_value,l.after_value,l.note,l.command_key,
                       o.sku_id,o.quantity,o.product_name
                FROM nx_robot_operation l
                LEFT JOIN nx_robot_order o ON l.action='DEVICES_GRANT' AND o.user_id=l.user_id
                    AND o.order_no=JSON_UNQUOTE(JSON_EXTRACT(l.after_value,'$.orderNo'))
                WHERE l.user_id=? ORDER BY l.id DESC LIMIT ? OFFSET ?
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            String action = rs.getString(3);
            JsonNode before = readLogValue(userId, action, rs.getString(4));
            JsonNode after = readLogValue(userId, action, rs.getString(5));
            String sku = rs.getString(8);
            if (sku != null) {
                var grant = (com.fasterxml.jackson.databind.node.ObjectNode) after;
                grant.put("skuId", sku);
                grant.put("quantity", rs.getInt(9));
                grant.put("productName", rs.getString(10));
            }
            RobotOperationLog log = RobotOperationLog.project(action, before, after);
            row.put("at", at(rs.getTimestamp(1)));
            row.put("operator", rs.getString(2));
            row.put("operatorIdentity", directory.resolveActor(null, rs.getString(2), rs.getTimestamp(1).toLocalDateTime()));
            row.put("action", log.action());
            if ("SUPPORT_AGENT".equals(action)) {
                row.put("before", agentLog(log.before(), before, directory));
                row.put("after", agentLog(log.after(), after, directory));
            } else {
                row.put("before", log.before());
                row.put("after", log.after());
            }
            row.put("note", rs.getString(6));
            row.put("commandKey", rs.getString(7));
            return row;
        }, userId, pageSize, (pageNum - 1L) * pageSize);
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    private Object agentLog(Object projected, JsonNode stored,
            ffdd.opsconsole.shared.admin.AdminIdentities.Directory directory) {
        if (!(projected instanceof Map<?, ?> values) || stored == null) return projected;
        Map<Object, Object> result = new LinkedHashMap<>(values);
        result.put("supportAgentIdentity", directory.byId(stored.path("id").asLong()));
        return result;
    }

    private Map<String, Object> requireRow(long userId) {
        var rows = db.query(COLUMNS + ACCOUNTS + " WHERE r.id=?", (rs, i) -> profile(rs, true), userId);
        if (rows.isEmpty()) throw unknown();
        return rows.get(0);
    }

    SlotUsage slotUsage(long userId) {
        var now = LocalDateTime.now(clock);
        return db.queryForObject("""
                SELECT (SELECT COUNT(*) FROM nx_robot_device d WHERE d.user_id=? AND d.slot_state='ACTIVE'
                        AND (d.phone_device=0 OR phone.allowed)),
                       EXISTS(SELECT 1 FROM nx_robot_trial WHERE user_id=? AND status='ACTIVE'
                              AND TIMESTAMPADD(DAY,grace_days,expires_at)>?),
                       phone.allowed
                FROM (SELECT NOT EXISTS(
                    SELECT 1 FROM nx_robot_session WHERE user_id=? AND surface<>'APP' AND revoked=0 AND expires_at>?
                ) allowed) phone
                """, (rs, i) -> new SlotUsage(rs.getLong(1), rs.getInt(2), rs.getBoolean(3)),
                userId, userId, now, userId, now);
    }

    record SlotUsage(long active, int trials, boolean phoneAllowed) {
        // A robot order reserves nothing before payment. Balance payment delivers in the same transaction.
        int reservedOrders() { return 0; }
        long used() { return active + trials; }
    }

    private Map<String, Object> profile(ResultSet rs, boolean full) throws SQLException {
        long id = rs.getLong("id");
        Map<String, Object> row = reference(id, rs.getString("nickname"));
        String phone = rs.getString("phone");
        row.put("phoneFull", phone);
        Timestamp changed = rs.getTimestamp("phone_changed_at");
        row.put("phoneNotice", changed == null ? null : Map.of("kind", phone == null ? "NO_NUMBER" : "AUTO_CHANGED",
                "oldPhoneMasked", rs.getString("previous_phone_masked"), "changedAt", at(changed)));
        row.put("rank", rs.getString("rank_code"));
        row.put("rankSource", rs.getString("rank_source"));
        row.put("usdt", decimal(rs.getBigDecimal("usdt")));
        row.put("uvt", decimal(rs.getBigDecimal("uvt")));
        Object sponsor = rs.getObject("sponsor_id");
        row.put("sponsor", sponsor == null ? null : reference(((Number) sponsor).longValue(), rs.getString("sponsor_name")));
        row.put("directCount", rs.getLong("direct_count"));
        row.put("deviceCount", rs.getLong("device_count"));
        row.put("pendingCount", rs.getLong("pending_payouts") + rs.getLong("pending_ambassadors"));
        row.put("supportAgent", Map.of("id", Long.toString(rs.getLong("advisor_id")), "name", rs.getString("advisor_name")));
        row.put("tags", decode(rs.getString("tags"), List.class));
        row.put("status", status(rs.getBoolean("enabled")));
        row.put("registeredAt", at(rs.getTimestamp("registered_at")));
        if (full) {
            row.put("language", rs.getString("language"));
            row.put("inviteCode", rs.getString("invite_code"));
            String avatar = rs.getString("avatar_url");
            row.put("avatarUrl", avatar == null ? null : avatarImages.issueRobotUrl(rs.getLong("id"), avatar));
            row.put("remark", rs.getString("remark"));
            java.sql.Date firstPurchase = rs.getDate("earliest_purchase");
            row.put("earliestPurchasedAt", firstPurchase == null ? null : firstPurchase.toString());
            row.put("pendingWithdrawals", rs.getLong("pending_payouts"));
            row.put("pendingAmbassadorApplications", rs.getLong("pending_ambassadors"));
            row.put("conversationNo", rs.getString("conversation_no"));
        }
        return row;
    }

    private Map<String, Object> profileAudit(Map<String, Object> profile) {
        Map<String, Object> subset = new LinkedHashMap<>();
        for (String field : List.of("nickname", "language", "tags", "remark", "registeredAt")) {
            subset.put(field, profile.get(field));
        }
        return subset;
    }

    void lockAccount(long userId) {
        if (db.query("SELECT id FROM nx_robot_account WHERE id=? FOR UPDATE", (rs, index) -> rs.getLong(1), userId).isEmpty()) {
            throw unknown();
        }
    }

    public void lockActiveAccount(long userId) {
        var rows = db.query("SELECT enabled FROM nx_robot_account WHERE id=? FOR UPDATE",
                (rs, index) -> rs.getBoolean(1), userId);
        if (rows.isEmpty() || !rows.get(0)) throw new BizException(401, "USER_AUTH_REQUIRED");
    }

    public void lockTopology() {
        db.queryForObject("SELECT id FROM nx_robot_control WHERE id=1 FOR UPDATE", Long.class);
    }

    static String enabledAtSql(String userId, String at) {
        return """
                COALESCE((SELECT h.enabled FROM nx_robot_status_history h
                  WHERE h.user_id=%s AND h.changed_at<=%s ORDER BY h.changed_at DESC,h.id DESC LIMIT 1),1)=1
                """.formatted(userId, at).strip();
    }

    // The recorded maturity and status history also identify unpaid rewards forfeited during suspension.
    public static String forfeitedRewardSql(String userId, String dueAt) {
        return "(" + dueAt + "<=CURRENT_TIMESTAMP(6) AND NOT (" + enabledAtSql(userId, dueAt) + "))";
    }

    public static String deviceRewardForfeitureSql(String ownerId, String beneficiaryId, String businessDay, String dueAt) {
        String start = BusinessPeriodSql.storageStart(BusinessCalendar.GROWTH_TEAM, businessDay);
        String end = BusinessPeriodSql.storageStart(BusinessCalendar.GROWTH_TEAM, "DATE_ADD(" + businessDay + ",INTERVAL 1 DAY)");
        return """
                CASE WHEN %s THEN 'OWNER_DISABLED_ON_SOURCE_DAY'
                     WHEN %s THEN 'BENEFICIARY_DISABLED_ON_SOURCE_DAY'
                     WHEN %s THEN 'BENEFICIARY_DISABLED_AT_MATURITY'
                END
                """.formatted(disabledDuringSql(ownerId, start, end), disabledDuringSql(beneficiaryId, start, end),
                forfeitedRewardSql(beneficiaryId, dueAt)).strip();
    }

    public static String deviceRewardReasonSql(String ownerId) {
        return "COALESCE(e.forfeiture_reason,"
                + deviceRewardForfeitureSql(ownerId, "e.beneficiary_id", "e.business_day", "e.release_at") + ")";
    }

    private static String disabledDuringSql(String userId, String start, String end) {
        return """
                (NOT (%s) OR EXISTS(SELECT 1 FROM nx_robot_status_history h
                    WHERE h.user_id=%s AND h.enabled=0 AND h.changed_at>=%s AND h.changed_at<%s))
                """.formatted(enabledAtSql(userId, start), userId, start, end).strip();
    }

    private Map<String, Object> lockedWallet(long userId) {
        var rows = db.query("SELECT usdt,uvt FROM nx_robot_wallet WHERE user_id=? FOR UPDATE", (rs, i) -> {
            Map<String, Object> wallet = new LinkedHashMap<>();
            wallet.put("USDT", rs.getBigDecimal(1));
            wallet.put("UVT", rs.getBigDecimal(2));
            return wallet;
        }, userId);
        if (rows.isEmpty()) throw unknown();
        return rows.get(0);
    }

    private int lockPhoneAllocation() {
        return db.queryForObject("SELECT COALESCE(last_phone,0) FROM nx_robot_control WHERE id=2 FOR UPDATE", Integer.class);
    }

    private String nextPhone(int last) {
        String phone = allocatePhone(last);
        if (phone == null) throw new BizException(409, "ROBOT_PHONE_RANGE_EXHAUSTED");
        return phone;
    }

    private String allocatePhone(int last) {
        Integer number = availablePhone(last, Integer.MAX_VALUE);
        if (number == null && last > 0) number = availablePhone(0, last);
        if (number == null) return null;
        db.update("UPDATE nx_robot_control SET last_phone=? WHERE id=2", number);
        return number.toString();
    }

    private Integer availablePhone(int after, int limit) {
        int candidate = SupportedUserPhonePolicy.nextVietnamMobileNumber(after);
        while (candidate != 0 && candidate <= limit) {
            int end = Math.min(limit, SupportedUserPhonePolicy.lastNumberInVietnamMobileSegment(candidate));
            String phone = Integer.toString(candidate);
            boolean occupied = db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE phone=? FOR SHARE)
                        OR EXISTS(SELECT 1 FROM nx_user WHERE country_code IN ('+84','84') AND phone IN (?,?) FOR SHARE)
                    """, Boolean.class, phone, phone, "0" + phone);
            if (!occupied) return candidate;
            if (candidate < end) {
                String upper = Integer.toString(end);
                Integer gap = db.queryForObject("""
                        WITH occupied AS (
                            (SELECT CAST(phone AS UNSIGNED) AS number FROM nx_robot_account
                             WHERE phone BETWEEN ? AND ? FOR SHARE)
                            UNION
                            (SELECT CAST(phone AS UNSIGNED) FROM nx_user WHERE country_code IN ('+84','84')
                             AND ((phone BETWEEN ? AND ? AND CHAR_LENGTH(phone)=9)
                               OR (phone BETWEEN ? AND ? AND CHAR_LENGTH(phone)=10))
                             AND REGEXP_LIKE(phone,'^[0-9]+$') FOR SHARE)
                            UNION SELECT ?
                        ), ordered AS (
                            SELECT number, LEAD(number) OVER (ORDER BY number) AS next_number FROM occupied
                        )
                        SELECT MIN(number+1) FROM ordered
                         WHERE number<? AND (next_number IS NULL OR next_number>number+1)
                        """, Integer.class, phone, upper, phone, upper, "0" + phone, "0" + upper, candidate - 1, end);
                if (gap != null) return gap;
            }
            candidate = SupportedUserPhonePolicy.nextVietnamMobileNumber(end);
        }
        return null;
    }

    private void requireAdvisor(Long id) {
        if (id == null || support.eligibleAgent(id) != 1) throw new BizException(422, "ROBOT_SUPPORT_AGENT_INVALID");
    }

    private void requireSponsor(Long id) {
        if (id != null && !db.queryForObject("SELECT EXISTS(SELECT 1 FROM nx_robot_account WHERE id=?)", Boolean.class, id)) {
            throw new BizException(422, "ROBOT_SPONSOR_NOT_ROBOT");
        }
    }

    private List<TeamNode> descendants(long userId, int depth) {
        return db.query("""
                WITH RECURSIVE tree AS (
                    SELECT id,nickname,rank_code,enabled,sponsor_id,0 AS depth FROM nx_robot_account WHERE id=?
                    UNION ALL
                    SELECT child.id,child.nickname,child.rank_code,child.enabled,child.sponsor_id,tree.depth+1
                    FROM tree JOIN nx_robot_account child ON child.sponsor_id=tree.id
                    WHERE (?=0 OR tree.depth<?)
                )
                SELECT id,nickname,rank_code,enabled,sponsor_id,depth FROM tree ORDER BY depth,id
                """, (rs, index) -> new TeamNode(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
                rs.getObject(5, Long.class), rs.getInt(6)), userId, depth, depth);
    }

    private List<TeamNode> selected(TeamStatus request) {
        if (request.rootUserId() != null && "TREE".equals(request.scope()) && request.userIds() == null) {
            List<TeamNode> nodes = descendants(request.rootUserId(), 0);
            if (nodes.isEmpty()) throw unknown();
            return nodes;
        }
        if (request.rootUserId() != null || request.scope() != null || request.userIds() == null
                || request.userIds().isEmpty() || request.userIds().size() > 100
                || request.userIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw new BizException(422, "ROBOT_STATUS_TARGET_INVALID");
        }
        List<TeamNode> result = new ArrayList<>();
        for (long id : request.userIds().stream().distinct().sorted().toList()) {
            List<TeamNode> rows = db.query("""
                    SELECT id,nickname,rank_code,enabled,sponsor_id FROM nx_robot_account WHERE id=?
                    """, (rs, index) -> new TeamNode(rs.getLong(1), rs.getString(2), rs.getString(3),
                    rs.getBoolean(4), rs.getObject(5, Long.class), 0), id);
            if (rows.isEmpty()) throw unknown();
            result.add(rows.get(0));
        }
        return result;
    }

    private record TeamNode(long userId, String nickname, String rank, boolean enabled, Long parent, int level) {
        Map<String, Object> ref() { return reference(userId, nickname); }
    }

    void record(long userId, String action, Object before, Object after, String note, String key) {
        recordAs("ADMIN", AdminActorResolver.resolve(null), userId, action, before, after, note, key);
    }

    void recordBankSupplement(long userId, String bankCode, String key) {
        recordAs("USER", "user:" + userId, userId, "APP_BANK_BENEFICIARY_BANK_SET", Map.of("bankCode", ""),
                Map.of("bankCode", bankCode, "beneficiaryNo", "BANK:" + userId), null, key);
    }

    void recordBackfill(long userId, RobotDeviceEarningsService.BackfillOutcome outcome, String note, String key) {
        var rejection = outcome.rejection();
        var result = new LinkedHashMap<>(outcome.summary());
        if (rejection != null) {
            result.put("businessCode", rejection.getCode());
            result.put("businessMessage", rejection.getMessage());
        }
        recordAs("ADMIN", AdminActorResolver.resolve(null), userId, "EARNINGS_BACKFILL", null, result,
                note, key, rejection == null ? "SUCCESS" : "REJECTED");
    }

    private void recordAs(String actorType, String actor, long userId, String action, Object before, Object after,
                          String note, String key) {
        recordAs(actorType, actor, userId, action, before, after, note, key, "SUCCESS");
    }

    private void recordAs(String actorType, String actor, long userId, String action, Object before, Object after,
                          String note, String key, String result) {
        String payoutNetwork = switch (action) {
            case "PAYOUT_BANK_CARD" -> "BANK";
            case "PAYOUT_ADDRESS" -> (String) ((Map<?, ?>) after).get("network");
            default -> null;
        };
        String beforeValue = encode(before);
        String afterValue = encode(after);
        if (payoutNetwork != null) {
            String purpose = payoutLogPurpose(userId, action);
            beforeValue = beforeValue == null ? null : encode(secrets.encrypt(beforeValue, purpose));
            afterValue = encode(secrets.encrypt(afterValue, purpose));
        }
        db.update("""
                INSERT INTO nx_robot_operation(user_id,actor,action,before_value,after_value,note,command_key)
                VALUES (?,?,?,?,?,?,?)
                """, userId, actor, action, beforeValue, afterValue, note, key);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("robot", true);
        // Payout account values belong to the C7 log, whose read permission is separate from A4.
        details.put("before", payoutNetwork == null ? before : null);
        details.put("after", payoutNetwork == null ? after : Map.of("network", payoutNetwork));
        details.put("operationNote", note);
        details.put("commandKey", key);
        audit.recordRequired(AuditLogWriteRequest.builder().action("C7_ROBOT_" + action)
                .resourceType("ROBOT_ACCOUNT").resourceId(Long.toString(userId)).actorType(actorType)
                .actorUsername(actor).result(result).detail(details).build());
    }

    private JsonNode readLogValue(long userId, String action, String stored) {
        JsonNode value = decode(stored, JsonNode.class);
        if (value != null && value.isTextual() && ("PAYOUT_BANK_CARD".equals(action) || "PAYOUT_ADDRESS".equals(action))) {
            return decode(secrets.decrypt(value.textValue(), payoutLogPurpose(userId, action)), JsonNode.class);
        }
        if ("APP_PAYOUT_ADDRESS_CHANGED".equals(action) && value != null && value.hasNonNull("addressCiphertext")) {
            String network = value.get("network").asText();
            String address = secrets.decrypt(value.get("addressCiphertext").asText(), RobotPayoutService.destinationKey(userId, network));
            return json.createObjectNode().put("network", network).put("address", address);
        }
        return value;
    }

    private static String payoutLogPurpose(long userId, String action) {
        return "robot-operation:" + userId + ":" + action;
    }

    String at(Timestamp timestamp) {
        return timestamp.toLocalDateTime().atZone(clock.getZone()).toOffsetDateTime().toString();
    }

    private LocalDateTime registrationTime(OffsetDateTime supplied) {
        var now = clock.instant();
        var instant = supplied == null ? now : supplied.toInstant();
        if (instant.isAfter(now)) throw new BizException(422, "ROBOT_DATE_IN_FUTURE");
        return LocalDateTime.ofInstant(instant, clock.getZone());
    }

    private static Map<String, Object> reference(long id, String nickname) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("userId", Long.toString(id));
        ref.put("userNo", "U" + id);
        ref.put("nickname", nickname);
        return ref;
    }

    private static void checkLoginPassword(String password, String phone) {
        if (!AppUserRegistrationService.validPassword(password, phone)) {
            throw new BizException(422, "USER_NEW_PASSWORD_POLICY_REJECTED");
        }
    }

    private static List<String> checkTags(List<String> values) {
        if (values == null) return List.of();
        if (values.size() > TAGS.size() || values.stream().anyMatch(value -> value == null || !TAGS.contains(value))) {
            throw new BizException(422, "VALIDATION_FAILED");
        }
        return values.stream().distinct().toList();
    }

    private static String language(String value) {
        if (value == null || !InterfaceLanguages.CODES.contains(value)) throw new BizException(400, "ROBOT_LANGUAGE_INVALID");
        return value;
    }

    private static String asset(String value) {
        if (!"USDT".equals(value) && !"UVT".equals(value)) throw new BizException(422, "ROBOT_AMOUNT_INVALID");
        return value;
    }

    static BigDecimal amount(String value) {
        if (value == null || !value.matches("[0-9]{1,16}(?:\\.[0-9]{1,8})?")) {
            throw new BizException(422, "ROBOT_AMOUNT_INVALID");
        }
        return new BigDecimal(value);
    }

    private static BigDecimal positive(BigDecimal amount) {
        if (amount.signum() <= 0) throw new BizException(422, "ROBOT_AMOUNT_INVALID");
        return amount;
    }

    static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String status(boolean enabled) {
        return enabled ? "ENABLED" : "DISABLED";
    }

    private static boolean enabled(String value, String error) {
        return switch (value) {
            case "ENABLED" -> true;
            case "DISABLED" -> false;
            default -> throw new BizException(422, error);
        };
    }

    private static boolean statusAction(String action) {
        if ("ENABLE".equals(action)) return true;
        if ("DISABLE".equals(action)) return false;
        throw new BizException(422, "ROBOT_STATUS_TARGET_INVALID");
    }

    static void checkPage(int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new BizException(422, "VALIDATION_FAILED");
    }

    private static String required(String value, int max) {
        String text = optional(value, max);
        if (text == null || text.isBlank()) throw new BizException(422, "VALIDATION_FAILED");
        return text;
    }

    static String optional(String value, int max) {
        if (value == null) return null;
        String text = value.trim();
        if (text.length() > max) throw new BizException(422, "VALIDATION_FAILED");
        return text;
    }

    private static BizException unknown() {
        return new BizException(404, "ROBOT_NOT_FOUND");
    }

    private String encode(Object value) {
        if (value == null) return null;
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Robot data serialization failed", e);
        }
    }

    private <T> T decode(String text, Class<T> type) {
        if (text == null) return null;
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Robot data unreadable", e);
        }
    }
}
