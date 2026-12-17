-- B322. Shared by the release migration and the fresh database bootstrap.
INSERT INTO nx_achievement
  (achievement_code, achievement_name, description, category, icon_key, accent_color,
   trigger_type, trigger_value, reward_points, sort_order, status, is_deleted)
VALUES
  ('STREAK_7', 'Team Growth Badge', 'Check in for 7 consecutive days and activate the Team Growth Badge.',
   'STREAK', 'streak-7', NULL, 'STREAK_DAYS', 7, 0, 7, 1, 0),
  ('STREAK_14', 'Check-in Streak Badge', 'Check in for 14 consecutive days and activate the Check-in Streak Badge.',
   'STREAK', 'streak-14', NULL, 'STREAK_DAYS', 14, 0, 14, 1, 0),
  ('STREAK_MASTER', 'Streak Master', '100-day check-in milestone badge',
   'STREAK', 'streak-master', '#F59E0B', 'STREAK_DAYS', 100, 0, 100, 1, 0)
AS badge
ON DUPLICATE KEY UPDATE
  achievement_name = badge.achievement_name, description = badge.description,
  category = badge.category, trigger_type = badge.trigger_type, trigger_value = badge.trigger_value,
  reward_points = 0, status = 1, is_deleted = 0;
