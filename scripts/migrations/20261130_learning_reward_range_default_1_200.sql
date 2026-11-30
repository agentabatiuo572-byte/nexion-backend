-- Advance the original B154 default without overwriting a range already set by an operator.
UPDATE nx_config_item
SET config_value = '{"min":1,"max":200,"revision":2}',
    remark = 'Learning course reward default set to 1–200 UVT'
WHERE config_key = 'learning.course.reward_range'
  AND status = 1 AND is_deleted = 0
  AND JSON_CONTAINS(IF(JSON_VALID(config_value), config_value, '{}'), '{"min":10,"max":50,"revision":1}');
