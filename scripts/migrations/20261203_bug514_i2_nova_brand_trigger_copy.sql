-- BUG-514 / I2-BE-16: supersede 20261119_i2_be06_nova_brand_trigger_copy.sql.
-- Zero-width boundaries preserve adjacent tokens and allow Chinese text next
-- to an asset ticker. Use the same case-sensitive pattern throughout.
SET @i2_legacy_asset_pattern = '(?<![A-Za-z0-9_])NEX(?![A-Za-z0-9_])';

CREATE TEMPORARY TABLE i2_legacy_nova_triggers (
  channel_key VARCHAR(64) CHARACTER SET ascii NOT NULL PRIMARY KEY,
  legacy_rule VARCHAR(255) NOT NULL,
  current_rule VARCHAR(255) NOT NULL
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO i2_legacy_nova_triggers (channel_key, legacy_rule, current_rule) VALUES
  ('market', '全网算力或 NEX 行情满足播报条件', '全网算力或 UVT 行情满足播报条件'),
  ('tradein', '符合 E3 以旧换新资格时触达', '符合以旧换新资格时触达'),
  ('eventClaim', 'H4 活动奖励进入可领取态时触达', '活动奖励进入可领取态时触达'),
  ('taskLockMonthly', 'H3 月度任务锁定累计条件满足时触达', '月度任务锁定累计条件满足时触达'),
  ('quest', 'H3 任务状态进入宽限、过期或周刷新时触达', '任务状态进入宽限、过期或周刷新时触达');

CREATE TEMPORARY TABLE i2_nova_copy_assert (
  clean TINYINT NOT NULL,
  CONSTRAINT nova_legacy_brand_copy_incomplete CHECK (clean = 1)
);

START TRANSACTION;

UPDATE nx_nova_template
   SET title_zh = REPLACE(title_zh, 'NexGrid', 'UVEL'),
       title_vi = REPLACE(title_vi, 'NexGrid', 'UVEL'),
       title_en = REPLACE(title_en, 'NexGrid', 'UVEL'),
       body_zh = REGEXP_REPLACE(REPLACE(body_zh, 'NexGrid', 'UVEL'), @i2_legacy_asset_pattern, 'UVT', 1, 0, 'c'),
       body_vi = REGEXP_REPLACE(REPLACE(body_vi, 'NexGrid', 'UVEL'), @i2_legacy_asset_pattern, 'UVT', 1, 0, 'c'),
       body_en = REGEXP_REPLACE(REPLACE(body_en, 'NexGrid', 'UVEL'), @i2_legacy_asset_pattern, 'UVT', 1, 0, 'c'),
       updated_at = NOW(),
       reason = CONCAT(COALESCE(reason, ''), ' | I2 retire legacy brand copy')
 WHERE is_deleted = 0
   AND CAST(operator AS BINARY) = 'system:migration'
   AND (REGEXP_LIKE(CONCAT_WS(' ', body_zh, body_vi, body_en), @i2_legacy_asset_pattern, 'c')
     OR REGEXP_LIKE(CONCAT_WS(' ', title_zh, title_vi, title_en, body_zh, body_vi, body_en), 'NexGrid', 'c'));

UPDATE nx_nova_channel c
  JOIN i2_legacy_nova_triggers t
    ON c.channel_key = t.channel_key AND CAST(c.trigger_rule AS BINARY) = CAST(t.legacy_rule AS BINARY)
   SET c.trigger_rule = t.current_rule,
       c.updated_at = NOW(),
       c.reason = CONCAT(COALESCE(c.reason, ''), ' | I2 trigger copy de-paged/branded')
 WHERE c.is_deleted = 0
   AND CAST(c.operator AS BINARY) = 'system:migration';

INSERT INTO i2_nova_copy_assert (clean)
SELECT NOT EXISTS (
  SELECT 1 FROM nx_nova_template
   WHERE is_deleted = 0
     AND CAST(operator AS BINARY) = 'system:migration'
     AND (REGEXP_LIKE(CONCAT_WS(' ', body_zh, body_vi, body_en), @i2_legacy_asset_pattern, 'c')
       OR REGEXP_LIKE(CONCAT_WS(' ', title_zh, title_vi, title_en, body_zh, body_vi, body_en), 'NexGrid', 'c'))
) AND NOT EXISTS (
  SELECT 1
    FROM nx_nova_channel c
    JOIN i2_legacy_nova_triggers t
      ON c.channel_key = t.channel_key AND CAST(c.trigger_rule AS BINARY) = CAST(t.legacy_rule AS BINARY)
   WHERE c.is_deleted = 0
     AND CAST(c.operator AS BINARY) = 'system:migration'
);

COMMIT;

DROP TEMPORARY TABLE i2_nova_copy_assert, i2_legacy_nova_triggers;
