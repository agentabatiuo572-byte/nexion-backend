-- B303 supplement. Run after 20261215_b303_important_notices.sql.
-- Only fill absent keys in original templates. JSON_INSERT preserves any existing reward.
UPDATE nx_important_notice_template
   SET content_json=JSON_INSERT(content_json,'$.zh.reward','','$.en.reward','','$.vi.reward','')
 WHERE version=1 AND updated_by IS NULL AND enabled=0
   AND JSON_CONTAINS_PATH(content_json,'all','$.zh.reward','$.en.reward','$.vi.reward')=0;
