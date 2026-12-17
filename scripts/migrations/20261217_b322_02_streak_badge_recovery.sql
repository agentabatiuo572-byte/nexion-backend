-- B322. After the catalog migration, recover only attempts that can no longer be retried.
-- Run in a dedicated mysql batch connection with the application storage time zone.
-- Stop and disconnect on the first error (no --force). Do not run on application startup.
START TRANSACTION;
SET @b322_now = NOW();

CREATE TEMPORARY TABLE b322_recovery AS
SELECT s.user_id, p.id AS power_up_id, p.power_up_code, a.id AS achievement_id, a.achievement_code
  FROM nx_streak_power_up p
  JOIN nx_achievement a ON a.achievement_code = p.badge_achievement_code
                       AND a.status = 1 AND a.is_deleted = 0
  JOIN nx_user_streak s ON s.current_streak < p.unlock_streak_days AND s.is_deleted = 0
  JOIN nx_admin_idempotency_record r
    ON r.scope = CONCAT('APP:DAILY_POWER_UP_ACTIVATE:USER:', s.user_id)
   AND r.idempotency_key = CONCAT('h5-power-up:', p.id) AND r.is_deleted = 0
  LEFT JOIN nx_user_streak_power_up u
    ON u.user_id = s.user_id AND u.power_up_code = p.power_up_code
 WHERE r.scope LIKE 'APP:DAILY_POWER_UP_ACTIVATE:USER:%'
   AND p.status = 1 AND p.is_deleted = 0
   AND (p.power_up_code, p.badge_achievement_code) IN
       (('ROYALTY_BOOST', 'STREAK_7'), ('STREAK_BADGE', 'STREAK_14'))
   AND (u.id IS NULL OR (u.is_deleted = 0 AND u.power_up_status <> 'ACTIVATED'));

INSERT INTO nx_user_streak_power_up
  (user_id, power_up_id, power_up_code, power_up_status, unlocked_at, activated_at,
   expires_at, created_at, updated_at, is_deleted)
SELECT user_id, power_up_id, power_up_code, 'ACTIVATED', @b322_now, @b322_now,
       NULL, @b322_now, @b322_now, 0
  FROM b322_recovery
ON DUPLICATE KEY UPDATE
  power_up_status = 'ACTIVATED', unlocked_at = @b322_now, activated_at = @b322_now,
  expires_at = NULL, updated_at = @b322_now;

INSERT INTO nx_user_achievement
  (user_id, achievement_id, achievement_code, achievement_status, unlocked_at, created_at, updated_at, is_deleted)
SELECT b.user_id, b.achievement_id, b.achievement_code, 'UNLOCKED', @b322_now, @b322_now, @b322_now, 0
  FROM b322_recovery b
  LEFT JOIN nx_user_achievement h
    ON h.user_id = b.user_id AND h.achievement_code = b.achievement_code AND h.is_deleted = 0
 WHERE h.id IS NULL;

DROP TEMPORARY TABLE b322_recovery;
COMMIT;
