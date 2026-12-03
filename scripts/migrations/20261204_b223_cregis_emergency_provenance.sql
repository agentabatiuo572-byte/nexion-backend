SET @b223_gate_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_cregis_provision_gate' AND COLUMN_NAME='assign_emergency_reason'
), 'SELECT 1', 'ALTER TABLE nx_cregis_provision_gate
    ADD COLUMN assign_emergency_reason VARCHAR(255) NULL,
    ADD COLUMN credit_emergency_reason VARCHAR(255) NULL,
    ADD COLUMN payout_emergency_reason VARCHAR(255) NULL,
    ADD COLUMN risk_pause_reason VARCHAR(64) NULL');
PREPARE b223_gate_stmt FROM @b223_gate_sql;
EXECUTE b223_gate_stmt;
DEALLOCATE PREPARE b223_gate_stmt;

SET @b223_network_sql = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='nx_cregis_network_switch' AND COLUMN_NAME='emergency_reason'
), 'SELECT 1', 'ALTER TABLE nx_cregis_network_switch ADD COLUMN emergency_reason VARCHAR(255) NULL');
PREPARE b223_network_stmt FROM @b223_network_sql;
EXECUTE b223_network_stmt;
DEALLOCATE PREPARE b223_network_stmt;

-- Match the versioned emergency alert so free-text approval reasons cannot create provenance.
UPDATE nx_cregis_provision_gate g
   SET assign_emergency_reason=IF(assign_enabled=0,COALESCE(assign_emergency_reason,SUBSTRING(switch_reason,11)),NULL),
       credit_emergency_reason=IF(credit_enabled=0,COALESCE(credit_emergency_reason,SUBSTRING(switch_reason,11)),NULL),
       payout_emergency_reason=IF(payout_enabled=0,COALESCE(payout_emergency_reason,SUBSTRING(switch_reason,11)),NULL)
 WHERE id=1 AND state='BLOCKED' AND switch_reason LIKE 'EMERGENCY:%'
   AND EXISTS(SELECT 1 FROM nx_cregis_risk_alert a WHERE a.kind='MANUAL_EMERGENCY_OFF' AND a.resolved_at IS NULL
              AND a.alert_key=CONCAT('manual-emergency-',g.version-1)
              AND SUBSTRING(a.evidence,LOCATE(',reason=',a.evidence)+8)=SUBSTRING(g.switch_reason,11));

UPDATE nx_cregis_network_switch n JOIN nx_cregis_provision_gate g ON g.id=1
   SET n.emergency_reason=SUBSTRING(g.switch_reason,11)
 WHERE n.deposit_enabled=0 AND n.emergency_reason IS NULL
   AND g.state='BLOCKED' AND g.switch_reason LIKE 'EMERGENCY:%'
   AND EXISTS(SELECT 1 FROM nx_cregis_risk_alert a WHERE a.kind='MANUAL_EMERGENCY_OFF' AND a.resolved_at IS NULL
              AND a.alert_key=CONCAT('manual-emergency-',g.version-1)
              AND SUBSTRING(a.evidence,LOCATE(',reason=',a.evidence)+8)=SUBSTRING(g.switch_reason,11));
