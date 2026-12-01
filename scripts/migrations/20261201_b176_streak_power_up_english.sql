UPDATE nx_streak_power_up
   SET power_up_name = CASE power_up_code
       WHEN 'ROYALTY_BOOST' THEN 'Team Growth Badge'
       WHEN 'STREAK_BADGE' THEN 'Check-in Streak Badge'
       WHEN 'CHECKIN_BOOST' THEN 'Check-in Boost'
       END
 WHERE is_deleted = 0
   AND ((power_up_code = 'ROYALTY_BOOST' AND BINARY power_up_name = '团队成长徽章')
     OR (power_up_code = 'STREAK_BADGE' AND BINARY power_up_name = '连续签到徽章')
     OR (power_up_code = 'CHECKIN_BOOST' AND BINARY power_up_name = '签到加成'));

UPDATE nx_streak_power_up
   SET effect_value = CASE power_up_code
       WHEN 'ROYALTY_BOOST' THEN CONCAT('Check in for ', unlock_streak_days, ' consecutive days to view Team Growth benefits.')
       WHEN 'STREAK_BADGE' THEN CONCAT('Check in for ', unlock_streak_days, ' consecutive days to unlock an exclusive badge.')
       END
 WHERE is_deleted = 0 AND effect_type = 'ROUTE_BADGE'
   AND ((power_up_code = 'ROYALTY_BOOST'
             AND BINARY effect_value = '连续签到 7 天可查看团队成长权益')
     OR (power_up_code = 'STREAK_BADGE'
             AND BINARY effect_value = '连续签到 14 天解锁专属徽章'));
