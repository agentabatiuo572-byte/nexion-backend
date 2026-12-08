package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.AppLearningCourseView;
import ffdd.opsconsole.content.domain.AppLearningOverview;
import ffdd.opsconsole.content.domain.AppLearningQuizResult;
import ffdd.opsconsole.content.domain.I18nLearningRepository;
import ffdd.opsconsole.content.domain.LearningCourseView;
import ffdd.opsconsole.content.domain.LearningProgressRow;
import ffdd.opsconsole.content.domain.LearningQuizReceipt;
import ffdd.opsconsole.content.domain.TutorialRewardRange;
import ffdd.opsconsole.content.dto.AppLearningQuizSubmitRequest;
import ffdd.opsconsole.growth.application.RobotQuestService;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.user.application.RobotAccountService;
import ffdd.opsconsole.user.application.RobotAppCommandStore;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import static ffdd.opsconsole.content.application.AppLearningService.*;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "nexion.robot", name = {"enabled", "phase2-first-enabled", "phase2-second-enabled"}, havingValue = "true")
public class RobotLearningService {
    private static final String PROGRESS = """
            SELECT course_id,course_version,progress_pct,attempts,last_score,completed_at,reward_uvt
            FROM nx_robot_learning_progress WHERE user_id=?
            """;
    private static final String ENVIRONMENT = "PRODUCTION";
    private final I18nLearningRepository courses;
    private final JdbcTemplate db;
    private final RobotAccountService accounts;
    private final RobotAppCommandStore commands;
    private final RobotQuestService quests;
    private final PlatformConfigFacade config;
    private final LearningAcceptanceSandboxGate runtime;

    @Transactional(readOnly = true)
    public ApiResult<AppLearningOverview> overview(long user, String language) {
        runtime.requireEnabled(ENVIRONMENT);
        var progress = new LinkedHashMap<CourseVersion, Progress>();
        for (var value : db.query(PROGRESS, this::readProgress, user)) {
            progress.put(new CourseVersion(value.row().courseId(), value.row().courseVersion()), value);
        }
        var result = courses.listPublishedCourses().stream().filter(course -> "published".equals(course.status()))
                .map(course -> view(course, language, progress.get(new CourseVersion(course.id(), course.version()))))
                .filter(java.util.Objects::nonNull).toList();
        var titles = new LinkedHashMap<String, String>();
        String locale = normalizeLanguage(language);
        BigDecimal earned = BigDecimal.ZERO;
        for (var entry : progress.entrySet()) {
            if (entry.getValue().reward() == null) continue;
            earned = earned.add(entry.getValue().reward());
            var version = entry.getKey();
            courses.findCourseVersion(version.id(), version.version())
                    .filter(snapshot -> List.of("PUBLISHED", "SUPERSEDED").contains(snapshot.status()))
                    .ifPresent(snapshot -> {
                        var copy = snapshot.payload();
                        String title = localized(locale, copy.titleZh(), copy.titleVi(), copy.titleEn(), copy.titleTranslations());
                        if (StringUtils.hasText(title)) titles.put(version.id() + "@" + version.version(), title);
                    });
        }
        int completed = (int) result.stream().filter(AppLearningCourseView::completed).count();
        return ApiResult.ok(new AppLearningOverview(result, completed, result.size(), earned, true, ENVIRONMENT, "", titles));
    }

    @Transactional(readOnly = true)
    public ApiResult<AppLearningCourseView> course(long user, String id, String language) {
        runtime.requireEnabled(ENVIRONMENT);
        var course = published(id, false);
        var result = view(course, language, progress(user, course));
        return result == null ? ApiResult.fail(404, "LEARNING_COURSE_UNAVAILABLE") : ApiResult.ok(result);
    }

    @Transactional
    public ApiResult<AppLearningCourseView> start(long user, String id, String version, String language) {
        runtime.requireEnabled(ENVIRONMENT);
        accounts.lockActiveAccount(user);
        var course = published(id, true);
        requireVersion(course, version);
        var copy = localizedCourse(course, language);
        if (copy == null) return ApiResult.fail(404, "LEARNING_COURSE_UNAVAILABLE");
        db.update("INSERT IGNORE INTO nx_robot_learning_progress(user_id,course_id,course_version,progress_pct) VALUES (?,?,?,1)",
                user, course.id(), course.version());
        var progress = progress(user, course);
        return ApiResult.ok(courseView(course, copy, progress.row(), progress.reward() != null, ENVIRONMENT, ""));
    }

    @Transactional
    public ApiResult<AppLearningQuizResult> complete(long user, String id, String version) {
        runtime.requireEnabled(ENVIRONMENT);
        accounts.lockActiveAccount(user);
        var course = published(id, true);
        requireVersion(course, version);
        if (course.quizQuestions() != null && !course.quizQuestions().isEmpty()) {
            return ApiResult.fail(409, "LEARNING_QUIZ_REQUIRED");
        }
        var progress = progress(user, course);
        return progress != null && progress.row().progressPct() == 100
                ? ApiResult.ok(result(course, 100, progress.row().attempts(), true, progress.reward()))
                : save(user, course, 100, 1, true);
    }

    @Transactional
    public ApiResult<AppLearningQuizResult> quiz(long user, String id, AppLearningQuizSubmitRequest request) {
        String key = quizKey(request.idempotencyKey());
        String version = request.expectedVersion().trim();
        var answers = request.answers();
        if (answers == null || answers.stream().anyMatch(answer -> answer == null || answer < 0)) {
            return ApiResult.fail(422, "LEARNING_QUIZ_ANSWERS_INVALID");
        }
        runtime.requireEnabled(ENVIRONMENT);
        accounts.lockActiveAccount(user);
        String scope = scope(id, version);
        String fingerprint = id + ":" + version + ":" + version + ":" + answers;
        var replay = commands.replay(user, scope, key, fingerprint, AppLearningQuizResult.class);
        if (replay != null) return replay;
        var course = published(id, true);
        requireVersion(course, version);
        var questions = course.quizQuestions();
        if (questions == null || questions.isEmpty()) return ApiResult.fail(409, "LEARNING_QUIZ_NOT_CONFIGURED");
        if (answers.size() != questions.size()) return ApiResult.fail(422, "LEARNING_QUIZ_ANSWERS_INVALID");
        var response = takeQuiz(user, course, progress(user, course), answers);
        commands.record(user, scope, key, fingerprint, response);
        return response;
    }

    private ApiResult<AppLearningQuizResult> takeQuiz(long user, LearningCourseView course, Progress progress, List<Integer> answers) {
        int attempts = progress == null ? 0 : progress.row().attempts();
        if (progress != null && progress.row().progressPct() == 100) {
            return ApiResult.ok(result(course, 100, attempts, true, progress.reward()));
        }
        if (attempts >= (course.retryLimit() == null ? 1 : course.retryLimit() + 1)) {
            return ApiResult.fail(409, "LEARNING_QUIZ_RETRY_LIMIT_REACHED");
        }
        int score;
        try {
            score = quizScore(course.quizQuestions(), answers);
        } catch (BizException ex) {
            return ApiResult.fail(ex.getCode(), ex.getMessage());
        }
        return save(user, course, score, attempts + 1, score >= (course.passScore() == null ? 100 : course.passScore()));
    }

    @Transactional
    public ApiResult<LearningQuizReceipt> receipt(long user, String id, String version, String rawKey) {
        runtime.requireEnabled(ENVIRONMENT);
        accounts.lockActiveAccount(user);
        String key = quizKey(rawKey);
        String scope = scope(id, version);
        var response = commands.result(user, scope, key, AppLearningQuizResult.class);
        if (response == null) {
            requireVersion(published(id, false), version);
            return ApiResult.ok(new LearningQuizReceipt("ABSENT", false, null, null));
        }
        String hash = db.queryForObject("""
                SELECT LOWER(HEX(request_hash)) FROM nx_robot_app_command WHERE user_id=? AND scope=? AND command_key=?
                """, String.class, user, scope, key);
        return ApiResult.ok(response.getCode() == 0
                ? new LearningQuizReceipt("COMMITTED", true, hash, response.getData())
                : new LearningQuizReceipt("FAILED", false, hash, null));
    }

    private ApiResult<AppLearningQuizResult> save(long user, LearningCourseView course, int score, int attempts, boolean passed) {
        BigDecimal reward = passed && course.rewardNex() != null && course.rewardNex().signum() > 0 ? course.rewardNex() : null;
        if (reward != null && !TutorialRewardRange.fromConfig(config.activeValue(TutorialRewardRange.CONFIG_KEY)).contains(reward)) {
            return ApiResult.fail(422, "LEARNING_REWARD_OUT_OF_RANGE");
        }
        String reference = reward == null ? null : "LEARN:" + user + ":" + sha256(course.id() + "|" + course.version());
        db.update("""
                INSERT INTO nx_robot_learning_progress
                  (user_id,course_id,course_version,progress_pct,attempts,last_score,reward_uvt,reward_bill_no,completed_at)
                VALUES (?,?,?,?,?,?,?,?,IF(?,CURRENT_TIMESTAMP(6),NULL)) ON DUPLICATE KEY UPDATE
                  progress_pct=VALUES(progress_pct),attempts=VALUES(attempts),last_score=VALUES(last_score),
                  reward_uvt=VALUES(reward_uvt),reward_bill_no=VALUES(reward_bill_no),completed_at=VALUES(completed_at)
                """, user, course.id(), course.version(), passed ? 100 : 50, attempts, score, reward,
                reference == null ? null : reference + ":UVT", passed);
        if (reward != null) accounts.credit(user, BigDecimal.ZERO, reward, "LEARNING_REWARD", reference);
        if (passed) quests.learningCompleted(user, course.id(), course.version());
        return ApiResult.ok(result(course, score, attempts, passed, reward));
    }

    private LearningCourseView published(String id, boolean lock) {
        return (lock ? courses.findPublishedCourseForUpdate(id) : courses.findPublishedCourse(id))
                .filter(course -> id.equals(course.id()) && "published".equals(course.status()))
                .orElseThrow(() -> new BizException(404, "LEARNING_COURSE_NOT_FOUND"));
    }

    private void requireVersion(LearningCourseView course, String version) {
        if (!course.version().equals(version.trim())) throw new BizException(409, "LEARNING_COURSE_VERSION_CONFLICT");
    }

    private AppLearningCourseView view(LearningCourseView course, String language, Progress progress) {
        var copy = localizedCourse(course, language);
        return copy == null ? null : courseView(course, copy, progress == null ? null : progress.row(),
                progress != null && progress.reward() != null, ENVIRONMENT, "");
    }

    private Progress progress(long user, LearningCourseView course) {
        return db.query(PROGRESS + " AND course_id=? AND course_version=?", this::readProgress,
                user, course.id(), course.version()).stream().findFirst().orElse(null);
    }

    private Progress readProgress(ResultSet row, int index) throws SQLException {
        return new Progress(new LearningProgressRow(row.getString(1), row.getString(2), row.getInt(3),
                row.getInt(4), row.getInt(5), row.getObject(6, LocalDateTime.class)), row.getBigDecimal(7));
    }

    private AppLearningQuizResult result(LearningCourseView course, int score, int attempts, boolean passed, BigDecimal reward) {
        return new AppLearningQuizResult(course.id(), course.version(), score, passed, passed,
                reward != null, reward == null ? BigDecimal.ZERO : reward, attempts, true, ENVIRONMENT, "");
    }

    private String quizKey(String raw) {
        if (!StringUtils.hasText(raw)) throw new BizException(422, "LEARNING_QUIZ_IDEMPOTENCY_KEY_REQUIRED");
        String value = raw.trim();
        if (value.length() < 8 || value.length() > 128) throw new BizException(422, "LEARNING_QUIZ_IDEMPOTENCY_KEY_INVALID");
        return value;
    }

    private String scope(String id, String version) { return "LEARNING_QUIZ:" + sha256(id + "|" + version.trim()); }
    private record CourseVersion(String id, String version) {}
    private record Progress(LearningProgressRow row, BigDecimal reward) {}
}
