[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'High')]
param(
  [string]$MySql = "D:\software\MySQL\MySQL Server 8.0\bin\mysql.exe"
)

$ErrorActionPreference = "Stop"
$root = Resolve-Path (Join-Path $PSScriptRoot "..")
$databaseEnvironment = & (Join-Path $PSScriptRoot "resolve_nexion_database_environment.ps1")
$JdbcUrl = $databaseEnvironment.JdbcUrl
$Username = $databaseEnvironment.Username
$Password = $databaseEnvironment.Password
$migrations = @(
  # Startup is fail-closed unless the classic API permission graph exists.
  # Keep its rerunnable canonical entry in the controlled sequence so a fresh
  # schema can satisfy the same invariant as an upgraded database.
  (Join-Path $root "scripts\migrations\20260712_rbac_classic.sql"),
  # H1 is a runtime dependency of H8 reward projection and several finance
  # gates.  Fresh schemas must receive the canonical rhythm keys before any
  # acceptance endpoint is opened; H8 also owns its permission/menu contract.
  (Join-Path $root "scripts\migrations\20261120_lc_h1_rhythm.sql"),
  (Join-Path $root "scripts\migrations\20260711_rhythm_configurable.sql"),
  (Join-Path $root "scripts\migrations\20260722_h_domain_closure.sql"),
  (Join-Path $root "scripts\migrations\20260909_h5_legacy_milestone_reward.sql"),
  # User registration publishes the canonical auth.register_completed event,
  # and referral binding publishes referral.bound in the same transaction.
  # Register both schemas before any acceptance account is allowed to exist.
  (Join-Path $root "scripts\migrations\20260717_a4_event_governance_closure.sql"),
  (Join-Path $root "scripts\migrations\20260727_l1_kpi_event_chain_closure.sql"),
  (Join-Path $root "scripts\migrations\20260729_a1_admin_account_status_cas.sql"),
  (Join-Path $root "scripts\migrations\20260729_c2_account_list_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260729_l2_report_export_artifact_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260729_h003_registration_otp_client_ip.sql"),
  (Join-Path $root "scripts\migrations\20260730_f5_commission_anomaly_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260801_admin_idempotency_expiry_recovery.sql"),
  (Join-Path $root "scripts\migrations\20260801_admin_idempotency_expiry_claim_index.sql"),
  (Join-Path $root "scripts\migrations\20261108_b38_unknown_operation_investigation.sql"),
  (Join-Path $root "scripts\migrations\20261108_b38_unknown_operation_target_membership.sql"),
  # The canonical schema intentionally keeps the pre-D2 withdrawal shape. D5
  # migrations below address columns created by this rerunnable prerequisite,
  # so a fresh database must apply it before the 20260807 hard blockers.
  (Join-Path $root "scripts\migrations\20260720_d2_withdrawal_closure.sql"),
  # Historical D2 bytes are registered; narrow its SUPPORT grants with a forward step.
  (Join-Path $root "scripts\migrations\20261015_support_d2_grant_retirement.sql"),
  # The classic seed still contains three historical D3 threshold permissions.
  # Apply the authoritative D3 closure immediately afterwards so those retired
  # capabilities cannot be resurrected in a fresh acceptance database.
  (Join-Path $root "scripts\migrations\20260720_d3_treasury_closure.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_d3_void_legacy_opening.sql"),
  (Join-Path $root "scripts\migrations\20260807_nexion_hard_blockers.sql"),
  (Join-Path $root "scripts\migrations\20261108_earnings_release_source_ref_index.sql"),
  (Join-Path $root "scripts\migrations\20260807_k6_evidence_hardening.sql"),
  (Join-Path $root "scripts\migrations\20260807_remove_kyc_runtime.sql"),
  (Join-Path $root "scripts\migrations\20260808_d7_payout_vnd_config.sql"),
  (Join-Path $root "scripts\migrations\20261203_b205_b206_bank_channel_operator.sql"),
  (Join-Path $root "scripts\migrations\20260809_m5_content_rbac_closure.sql"),
  (Join-Path $root "scripts\migrations\20260809_bep20_withdrawal_toggle.sql"),
  # BUG-556: repair only the factory primary/mirror pair; operator-changed rows have different timestamps.
  (Join-Path $root "scripts\migrations\20261121_bug556_bep20_mirror_consistency.sql"),
  (Join-Path $root "scripts\migrations\20260810_e18_task_assignment_runtime.sql"),
  (Join-Path $root "scripts\migrations\20260810_f5_commission_reissue_atomicity.sql"),
  (Join-Path $root "scripts\migrations\20260810_ab_pending_closure.sql"),
  (Join-Path $root "scripts\migrations\20260828_cd_finance_canonical.sql"),
  (Join-Path $root "scripts\migrations\20260810_kl_janus_applied_proof.sql"),
  (Join-Path $root "scripts\migrations\20260812_auth_environment_identity_namespace.sql"),
  (Join-Path $root "scripts\migrations\20260828_development_passkey_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260813_user_registration_client_ip.sql"),
  (Join-Path $root "scripts\migrations\20260811_f4_l6_acceptance_schema.sql"),
  (Join-Path $root "scripts\migrations\20260811_f15_leadership_pool_authoritative_config.sql"),
  (Join-Path $root "scripts\migrations\20260811_f15_leadership_pool_config_blocked_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260811_g2_exchange_execution_mutex.sql"),
  # Existing databases may predate G4's shared transaction mutex row.
  (Join-Path $root "scripts\migrations\20261013_g4_config_mutation_mutex.sql"),
  (Join-Path $root "scripts\migrations\20261025_h4_wheel_payout_mutex.sql"),
  (Join-Path $root "scripts\migrations\20261025_h4_event_mutex.sql"),
  (Join-Path $root "scripts\migrations\20260811_a2_a4_runtime_policy_closure.sql"),
  (Join-Path $root "scripts\migrations\20260811_f5_commission_export_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260811_l6_source_environment_schema.sql"),
  (Join-Path $root "scripts\migrations\20260811_l6_h5_runtime_contract_fix.sql"),
  (Join-Path $root "scripts\migrations\20260811_l6_h5_active_route_catalog.sql"),
  (Join-Path $root "scripts\migrations\20260811_janus_executor_claim_nonce.sql"),
  (Join-Path $root "scripts\migrations\20260813_compute_share_enrollment.sql"),
  (Join-Path $root "scripts\migrations\20260813_developer_access_request.sql"),
  (Join-Path $root "scripts\migrations\20260814_team_ambassador_application.sql"),
  # Seed missing policy only on startup and keep the managed migration immutable.
  (Join-Path $root "scripts\local\20260816_team_ambassador_policy.sql"),
  # Upgraded F4 databases may predate the mapper's audit projections.
  (Join-Path $root "scripts\migrations\20260905_team_ambassador_policy_audit_columns.sql"),
  (Join-Path $root "scripts\migrations\20260813_user_self_service.sql"),
  (Join-Path $root "scripts\migrations\20260905_password_command_receipts.sql"),
  (Join-Path $root "scripts\migrations\20260905_password_command_user_scope.sql"),
  (Join-Path $root "scripts\migrations\20260816_withdrawal_attempt_authority.sql"),
  (Join-Path $root "scripts\migrations\20260816_developer_api_keys_webhooks.sql"),
  (Join-Path $root "scripts\migrations\20260816_onboarding_calibration_authority.sql"),
  (Join-Path $root "scripts\migrations\20260817_onboarding_phone_activation.sql"),
  (Join-Path $root "scripts\migrations\20260816_store_product_notification.sql"),
  (Join-Path $root "scripts\migrations\20260816_payment_method_run_scope.sql"),
  (Join-Path $root "scripts\migrations\20260817_p2_product_specifications.sql"),
  (Join-Path $root "scripts\migrations\20260817_notification_preferences.sql"),
  (Join-Path $root "scripts\migrations\20260817_developer_access_governance.sql"),
  (Join-Path $root "scripts\migrations\20260817_legal_terms_versioned.sql"),
  # The local canonical PRODUCTION rail must never depend on an acceptance
  # placeholder. Publish the conservative vi/zh/en v6 baseline without
  # overwriting later operator-owned CMS edits or revocations.
  (Join-Path $root "scripts\migrations\20260902_legal_terms_formal_publish.sql"),
  (Join-Path $root "scripts\migrations\20260817_h7_voucher_cadence.sql"),
  (Join-Path $root "scripts\migrations\20260817_genesis_holder_policy.sql"),
  (Join-Path $root "scripts\migrations\20260820_e2_task_price_history.sql"),
  (Join-Path $root "scripts\migrations\20260820_i4_homepage_trust_content.sql"),
  (Join-Path $root "scripts\migrations\20260821_h2_trial_card_offer.sql"),
  (Join-Path $root "scripts\migrations\20260823_withdrawal_terminal_refund_projection.sql"),
  # Add missing order snapshots without replaying historical event or risk rewrites.
  (Join-Path $root "scripts\migrations\20261015_withdrawal_order_schema_readiness.sql"),
  (Join-Path $root "scripts\migrations\20260823_team_hardware_quota_product_alignment.sql"),
  (Join-Path $root "scripts\migrations\20260823_withdrawal_submitted_schema_alignment.sql"),
  (Join-Path $root "scripts\migrations\20261108_b42_withdrawal_compliance_event_schema.sql"),
  (Join-Path $root "scripts\migrations\20260823_d2_lifecycle_event_schema_alignment.sql"),
  (Join-Path $root "scripts\migrations\20260824_nova_conversation_history.sql"),
  (Join-Path $root "scripts\migrations\20260909_app_conversation_dismissal.sql"),
  (Join-Path $root "scripts\migrations\20260825_product_inventory_mode.sql"),
  (Join-Path $root "scripts\migrations\20260825_payment_method_expiry_label.sql"),
  (Join-Path $root "scripts\migrations\20260825_vietqr_receipt_evidence.sql"),
  (Join-Path $root "scripts\migrations\20260826_h2_trial_product_catalog.sql"),
  (Join-Path $root "scripts\migrations\20260826_product_trial_eligibility.sql"),
  (Join-Path $root "scripts\migrations\20260826_trial_conversion_order_backfill.sql"),
  # Genesis qualification is exclusively server-authoritative. Seed the three
  # canonical eligibility keys and retire the former four-channel any-of rows.
  (Join-Path $root "scripts\migrations\20260827_genesis_unified_eligibility.sql"),
  # H2's two canonical conversion paths publish one trial.redeemed contract.
  # Register the shared settlement + order fields before the scheduler runs.
  (Join-Path $root "scripts\migrations\20260829_trial_redeemed_event_schema_alignment.sql"),
  (Join-Path $root "scripts\migrations\20260829_commission_paid_schema_revision_closure.sql"),
  (Join-Path $root "scripts\migrations\20260829_vrank_projection_closure.sql"),
  # App device commands require their own canonical A4 schemas, not admin.* aliases.
  (Join-Path $root "scripts\migrations\20260831_app_device_command_event_schema.sql"),
  # Six audited business publishers require exact A4 fields before accepting writes.
  (Join-Path $root "scripts\migrations\20260831_business_event_schema_closure.sql"),
  (Join-Path $root "scripts\migrations\20260829_f5_commission_mutation_event_schema.sql"),
  # State reads also publish H2 transitions. Register the grace event and its
  # exact properties before the backend accepts requests or starts schedulers.
  (Join-Path $root "scripts\migrations\20260831_trial_grace_entered_event_schema.sql"),
  # Read-path performance only; preserves receipt/ledger truth and verifies exact index shapes.
  (Join-Path $root "scripts\migrations\20260831_app_statistics_read_indexes.sql"),
  # App wallet bill keyset reads retain scope and ordering without deep offset scans.
  (Join-Path $root "scripts\migrations\20260831_app_wallet_bills_cursor_index.sql"),
  # App task-assignment previews use the per-device recent-task index on upgraded databases too.
  (Join-Path $root "scripts\migrations\20260907_task_assignment_recent_read_index.sql"),
  (Join-Path $root "scripts\migrations\20260914_polling_read_indexes.sql"),
  (Join-Path $root "scripts\migrations\20261107_nova_business_candidate_index.sql"),
  (Join-Path $root "scripts\migrations\20260914_wallet_reconciliation_read_index.sql"),
  (Join-Path $root "scripts\migrations\20260914_task_assignment_active_read_index.sql"),
  # App compute-receipt cursor reads retain per-user issued high-water boundaries.
  (Join-Path $root "scripts\migrations\20260907_task_receipt_cursor_index.sql"),
  # Globe reads active jobs and last-hour completions without scanning task history.
  (Join-Path $root "scripts\migrations\20260831_globe_task_read_index.sql"),
  # H3 mission category and direct App route are configured in PC and persisted by Java.
  (Join-Path $root "scripts\migrations\20260901_h3_mission_presentation_config.sql"),
  # Never-opened mission drafts need a durable lifecycle marker; existing rows stay UNKNOWN.
  (Join-Path $root "scripts\migrations\20261117_h3_mission_content_state.sql"),
  (Join-Path $root "scripts\migrations\20260901_genesis_showcase_authority.sql"),
  # Store bundle prices and App checkout read the same operator-owned E1 ladder.
  (Join-Path $root "scripts\migrations\20260902_bundle_discount_authority.sql"),
  # H3 current-instance authority and H8 public reward gate close two App P1 findings.
  (Join-Path $root "scripts\migrations\20260901_h3_instances_h8_referral_gate.sql"),
  # Day One successful page reads use a durable per-instance source receipt before outbox dispatch.
  (Join-Path $root "scripts\migrations\20260907_h3_day_one_page_observation_receipt.sql"),
  # Server-observed H3 weekly counters are intentionally empty at deploy; no historical participation is backfilled.
  (Join-Path $root "scripts\migrations\20260907_h3_weekly_participation.sql"),
  # Weekly H3 completions publish the existing strict quest.completed A4 contract.
  # Exchange/referral thresholds are prospective server-derived H3 facts; their binding rows are idempotent.
  (Join-Path $root "scripts\migrations\20260907_h3_weekly_exchange_referral.sql"),
  # H3 reward policy is provisioned independently of existing task bindings.
  (Join-Path $root "scripts\migrations\20261120_lc_h3_mission_alignment.sql"),
  # New registrations freeze their H3 Day-One member, binding, reward, and deadline snapshot.
  # This is create-only: legacy rows remain explicitly unverifiable.
  (Join-Path $root "scripts\migrations\20260909_h3_day_one_instance_snapshot.sql"),
  (Join-Path $root "scripts\migrations\20261016_h3_weekly_definition_snapshot.sql"),
  (Join-Path $root "scripts\migrations\20261018_h3_regional_weekly_period.sql"),
  (Join-Path $root "scripts\migrations\20261106_h3_weekly_phase_multiplier.sql"),
  # Restore missing Day One definitions and receipts without reopening existing bindings.
  (Join-Path $root "scripts\migrations\20261119_h3_invite_friend_registration_binding.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_h3_missing_bindings.sql"),
  # Lifetime purchase quota release must follow the reservation made by the
  # exact order line, never today's mutable SKU policy.
  (Join-Path $root "scripts\migrations\20260902_order_quota_reservation_lineage.sql"),
  (Join-Path $root "scripts\migrations\20260902_order_quota_gate_generation.sql"),
  # HDPay hosted pay-in dispatch and signed callback observations are durable
  # before the App is allowed to receive or resume a provider payment page.
  (Join-Path $root "scripts\migrations\20260901_hdpay_hosted_payin.sql"),
  # Signed callback + provider query confirmation settles wallet, ledger and
  # canonical intent atomically; mismatches are retained for manual review.
  (Join-Path $root "scripts\migrations\20260902_hdpay_callback_settlement.sql"),
  # A commerce order binds to one hosted pay-in intent; callback settlement
  # pays the order and activates devices without passing through the wallet.
  (Join-Path $root "scripts\migrations\20260903_hdpay_commerce_direct_purchase.sql"),
  # Submission becomes durably unknown before any network call. Legacy
  # PENDING rows are query-only recovery candidates and are never resubmitted.
  (Join-Path $root "scripts\migrations\20260904_hdpay_submission_unknown_before_network.sql"),
  (Join-Path $root "scripts\migrations\20261203_allpay_payin_provider.sql"),
  (Join-Path $root "scripts\migrations\20260907_hdpay_optional_manual_bank.sql"),
  # D1 orders and bank registration require the independent ADMIN confirmation fact.
  (Join-Path $root "scripts\migrations\20261004_hdpay_manual_confirmation.sql"),
  (Join-Path $root "scripts\migrations\20260915_hdpay_bank_withdrawal.sql"),
  # Every withdrawal submission checks retained bank-quote expiry records.
  (Join-Path $root "scripts\migrations\20260916_bank_beneficiary_verification.sql"),
  (Join-Path $root "scripts\migrations\20260916_hdpay_shared_config_request_ip.sql"),
  (Join-Path $root "scripts\migrations\20260915_l6_bank_withdrawal_route.sql"),
  # The inbox dismissal table entered the automatic migration chain as a
  # recorded-but-never-replayed baseline entry, so a baseline-built database
  # had no table and the App read returned an opaque 500. Re-assert it as a
  # forward, idempotent step for both fresh and upgraded databases.
  (Join-Path $root "scripts\migrations\20260918_app_conversation_dismissal_repair.sql"),
  # Upgraded databases kept I5 disclosure matrix rows while the versions they
  # reference were never provisioned (read-time seeding was retired and the
  # canonical G7 provisioning migration is not in this chain). The App then got
  # RISK_DISCLOSURE_PUBLISHED_VERSION_NOT_FOUND forever. Provision the published
  # v1 snapshots and repair only mappings that reference a missing version.
  (Join-Path $root "scripts\migrations\20260920_i5_published_disclosure_provisioning.sql"),
  # I5 local-sandbox data retirement requires operator review and is excluded
  # from normal startup. The isolated-rail guard below rejects it here.
  # Two published Help Center answers still describe a product shape the App does
  # not have: a 「我的 - 团队 - 等级进度」 hierarchy that never existed, and an
  # on-chain deposit flow (区块确认/交易哈希) while the only remote top-up rail is
  # VietQR/bank. Rewrites each answer only while it still carries the defective
  # text, so an operator correction is never overwritten.
  (Join-Path $root "scripts\migrations\20260920_help_faq_product_shape_repair.sql"),
  # L5 advertised a bound bi_l5_decrypt_export permission while the management API
  # permanently blocks plaintext PII export. Retire the permission and every live
  # role binding so the A8 dictionary, role grants and the L5 page agree that no
  # such capability exists. Must run after 20260712_rbac_classic.sql, which seeds it.
  (Join-Path $root "scripts\migrations\20260920_l5_retire_decrypt_export_permission.sql"),
  # OpsDeviceService publishes 'admin.device_deactivation_requested' for a
  # settlement-gated deactivation, but the type was never registered, so every
  # deferred deactivation threw A4_SCHEMA_NOT_REGISTERED. Register it with the
  # same property contract as its 'admin.device_deactivated' sibling.
  (Join-Path $root "scripts\migrations\20260920_register_deferred_device_deactivation_event.sql"),
  # F1 kept serving the retired "Nexion V-Rank" brand because the stored
  # team.ui.F.prize.name value predates the rename and the controller only falls
  # back to NexGrid when the key is absent. Rebrand only rows that still carry
  # the old token.
  (Join-Path $root "scripts\migrations\20260920_vrank_prize_brand_rebrand.sql"),
  # I3's cap policy copy said 「超出部分按 LIFO 淘汰」 while the mapper keeps the
  # newest N rows (ROW_NUMBER ... ORDER BY created_at DESC) and drops the oldest.
  # The wording was corrected in a migration that was never registered here, so
  # the console kept serving the contradictory copy. Register it.
  (Join-Path $root "scripts\migrations\20260920_i3_retention_policy_wording.sql"),
  # Three published Nova push templates still carry the retired "Nexion" brand in
  # all three languages, so real pushes kept showing it. Rewrite only rows that
  # still match the whole token; the Java RetiredBrandGate now blocks new
  # publishes of the same defect.
  (Join-Path $root "scripts\migrations\20261120_lc_i2_channels.sql"),
  (Join-Path $root "scripts\migrations\20260920_i2_nova_brand_retire.sql"),
  # E6's stored English download guide still led with test punctuation ("！！！Download
  # ..."). The page already refused to ship it, but the dirty value stayed in the
  # config table and was shown on every visit. Rewrite only the row that still leads
  # with test punctuation; the server-side gate now rejects new writes of the same
  # shape.
  (Join-Path $root "scripts\migrations\20260920_e6_download_copy_test_punctuation_cleanup.sql"),
  # Prepare the H4 localization branch without inserting unreviewed translations.
  # Existing ongoing events still need operator-approved copy configured in H4.
  (Join-Path $root "scripts\migrations\20260920_h4_event_localized_content.sql"),
  # I6 reported published entries whose body is literally "ccccc" but nothing ever
  # cleaned them up: the integrity scan gained the placeholder/retired-brand content
  # criteria, yet the offending rows stayed published, so every visit showed the same
  # unresolved list. Return only rows that still match the scan's own criteria to
  # draft; no replacement copy is invented.
  (Join-Path $root "scripts\migrations\20260921_i6_published_placeholder_text_cleanup.sql"),
  # The two later I6 retirements are deferred for a separate, data-checked release.
  # H3 recovery must have exactly one pending automatic migration.
  # The retired "Nexion" brand was only rewritten for one product row, so the App
  # catalogue and the E2 task list kept showing "NexionBox Pro v2" / "需 NexionRack".
  # Worse, the E2 requirement vocabulary is now a fixed server-side allowlist, so an
  # operator saving such a row got TASK_REQUIREMENT_INVALID -- the row could be shown
  # but not saved. Rewrite the remaining rows onto the current brand and the allowlist
  # wording; new writes are already blocked by RetiredBrandGate.
  (Join-Path $root "scripts\migrations\20260921_h2_e2_retired_brand_cleanup.sql"),
  # The payment-integration SKU "HDPay1U" is still reachable from the App store's
  # "more models" list. The publish gate would withhold it (no effective earnings),
  # so the live row must carry a nonzero yield; retire that row explicitly instead of
  # relying on the gate alone.
  (Join-Path $root "scripts\migrations\20260921_e1_retire_hdpay_test_sku.sql")
  # A6 acceptance-created roles leaked into the live role catalog. Retire only
  # the exact observed role codes if no account has ever been bound to them.
  (Join-Path $root "scripts\migrations\20260923_a6_acceptance_role_retirement.sql")
  # H3's three distinct product detail fact needs its exact weekly task binding.
  (Join-Path $root "scripts\migrations\20260923_h3_storefront_three_product_binding.sql")
  # Bind the remaining server-verified H3 weekly facts and pause unbound legacy tasks.
  (Join-Path $root "scripts\migrations\20260923_h3_weekly_event_gate.sql")
  # J4 readiness must point to its exact successful drill row. Historical rows stay unlinked.
  (Join-Path $root "scripts\migrations\20260924_j4_drill_execution_link.sql")
  # Exchange was omitted from H3's one-time business pause; preserve completed user rows.
  (Join-Path $root "scripts\migrations\20260925_h3_exchange_mission_gate.sql")
  # Pause-aware phone task timing must exist before assignment reads or settlement.
  (Join-Path $root "scripts\migrations\20260926_phone_task_pause_timing.sql")
  # The H3 quest claim outbox must accept its instance fields before wallet settlement.
  (Join-Path $root "scripts\migrations\20260927_h3_quest_claim_event_schema.sql")
  (Join-Path $root "scripts\migrations\20260928_phone_calibration_policy.sql")
  (Join-Path $root "scripts\migrations\20261101_direct_referral_bootstrap_compat.sql"),
  (Join-Path $root "scripts\migrations\20261006_seven_layer_direct_split.sql")
  # Cover the original cross-environment purchase source history lookup.
  (Join-Path $root "scripts\migrations\20261112_direct_referral_source_history_index.sql")
  # Locate either asset's pending recovery without changing settlement evidence columns.
  (Join-Path $root "scripts\migrations\20261113_direct_referral_pending_recovery_index.sql")
  # Cregis pay-in tables and wallet risk hold must exist before PROVIDER mode starts.
  (Join-Path $root "scripts\migrations\20260928_cregis_deposit.sql")
  # Maker/checker controls and reconciliation state must exist before PROVIDER mode starts.
  (Join-Path $root "scripts\migrations\20260928_cregis_controls_reconciliation.sql")
  (Join-Path $root "scripts\migrations\20261026_01_cregis_address_pool.sql")
  (Join-Path $root "scripts\migrations\20261026_02_cregis_address_pool_policy.sql")
  (Join-Path $root "scripts\migrations\20261022_01_cregis_exception_claim.sql")
  (Join-Path $root "scripts\migrations\20261022_02_cregis_exception_refund.sql")
  (Join-Path $root "scripts\migrations\20261022_03_cregis_reorg_resolution.sql")
  # Historical deposits must pass the policy snapshot preflight before PROVIDER mode starts.
  # Complete the retry-compatible install before replaying the immutable historical file.
  (Join-Path $root "scripts\migrations\20261028_00_cregis_deposit_policy_retry_compat.sql")
  (Join-Path $root "scripts\migrations\20261028_cregis_deposit_policy.sql")
  (Join-Path $root "scripts\migrations\20261124_b84_a_exposure_alert.sql")
  (Join-Path $root "scripts\migrations\20261124_b84_b_deposit_decimal_cutover.sql")
  (Join-Path $root "scripts\migrations\20261007_growth_promotions.sql")
  # Grant H4 capabilities only after the promotion permission rows exist on a fresh database.
  (Join-Path $root "scripts\migrations\20261022_04_h4_superadmin_permissions.sql")
  (Join-Path $root "scripts\migrations\20261007_growth_promotions_order_receipt.sql")
  (Join-Path $root "scripts\migrations\20261007_earnings_source_recovery.sql")
  (Join-Path $root "scripts\migrations\20261105_promotion_refund_balance_recovery.sql")
  (Join-Path $root "scripts\migrations\20261007_growth_promotions_list_snapshot.sql")
  (Join-Path $root "scripts\migrations\20261012_growth_promotions_snapshot_cleanup.sql")
  (Join-Path $root "scripts\migrations\20261007_growth_promotions_quota_restore.sql")
  # Its NEX-only CHECK rebuild is replaced by the UVT-compatible forward step below.
  (Join-Path $root "scripts\migrations\20261025_promotion_soft_delete.sql")
  (Join-Path $root "scripts\migrations\20261007_e4_wallet_bill_prerequisite.sql")
  (Join-Path $root "scripts\migrations\20261007_voucher_zero_payment.sql")
  (Join-Path $root "scripts\migrations\20261008_l6_promotion_reward_routes.sql")
  # Additive support capabilities require their schema before the current application boots.
  # Current fresh S3 initialization uses the same structure prerequisite before creating rules.
  (Join-Path $root "scripts\migrations\20260929_support_binding_rules_schema_20261015.sql")
  (Join-Path $root "scripts\migrations\20261001_support_enhancements_core.sql")
  (Join-Path $root "scripts\migrations\20261009_support_default_avatar.sql")
  (Join-Path $root "scripts\migrations\20261001_support_enhancements_bulk.sql")
  # Group structure is safe to install; legacy qualification cutover remains an explicit reviewed operation.
  (Join-Path $root "scripts\migrations\20261007_support_groups.sql")
  (Join-Path $root "scripts\migrations\20261009_support_timeout_segment.sql")
  (Join-Path $root "scripts\migrations\20261016_support_depth_limit_exclusion.sql")
  (Join-Path $root "scripts\migrations\20261009_e4_wallet_bill_compat.sql")
  # Startup replays the current guard; the old precision guard stays immutable in the release catalog.
  (Join-Path $root "scripts\migrations\20261009_e4_wallet_bill_schema_precision_forward.sql"),
  # ADMIN activity alone extends the 60min idle session; legacy absolute limits are retired.
  (Join-Path $root "scripts\migrations\20261009_admin_session_idle60.sql")
  (Join-Path $root "scripts\migrations\20261008_support_payment_attribution.sql")
  (Join-Path $root "scripts\migrations\20261008_support_payment_history_birth.sql")
  # AUTH and cash writers need the canonical fund schema before API startup.
  # Retire the historical fifth wallet trigger before replaying the four-trigger guard.
  (Join-Path $root "scripts\migrations\20261104_h4_holding_retire.sql")
  (Join-Path $root "scripts\migrations\20261011_support_fund_journal.sql")
  (Join-Path $root "scripts\migrations\20261011_support_fund_operations.sql")
  (Join-Path $root "scripts\migrations\20261107_support_fund_operation_directory_index.sql")
  (Join-Path $root "scripts\migrations\20261011_support_fund_operation_party.sql")
  # Old local reader definitions and interrupted grants are restored at this position.
  (Join-Path $root "scripts\migrations\20261011_support_fund_schema_reader.sql")
  (Join-Path $root "scripts\migrations\20261009_support_leaderboard_publication.sql")
  (Join-Path $root "scripts\migrations\20261003_support_ticket_creation_policy.sql")
  (Join-Path $root "scripts\migrations\20261003_support_ticket_binding_owner.sql")
  (Join-Path $root "scripts\migrations\20261016_g1_g7_event_property_revision_forward.sql")
  (Join-Path $root "scripts\migrations\20261017_h8_reward_mutation_mutex.sql")
  (Join-Path $root "scripts\migrations\20261019_app_single_session.sql")
  (Join-Path $root "scripts\migrations\20261019_phone_replacement_domain.sql")
  (Join-Path $root "scripts\migrations\20261019_phone_replacement_ops.sql")
  (Join-Path $root "scripts\migrations\20261021_g1_staking_app_visibility.sql")
  # STK-BE-01 closes the same persisted visibility/gate key after the historical seed;
  # the Java read default is already false and the old migration bytes stay unchanged.
  (Join-Path $root "scripts\migrations\20261118_stk_be01_staking_visibility_off.sql")
  (Join-Path $root "scripts\migrations\20261021_g1_staking_visibility_event.sql")
  (Join-Path $root "scripts\migrations\20261021_oauth_provider_first_login.sql")
  (Join-Path $root "scripts\migrations\20261027_app_conversation_user_clear.sql")
  (Join-Path $root "scripts\migrations\20261027_r1_business_calendar.sql")
  (Join-Path $root "scripts\migrations\20261028_h2_trial_early_purchase.sql")
  (Join-Path $root "scripts\migrations\20261028_janus_retirement.sql")
  (Join-Path $root "scripts\migrations\20261028_console_copy_plain.sql"),
  (Join-Path $root "scripts\migrations\20261028_zz_console_copy_seed_forward.sql")
  (Join-Path $root "scripts\migrations\20261028_h9_member_tick_default.sql")
  (Join-Path $root "scripts\migrations\20261028_e4_order_refund_reason.sql"),
  (Join-Path $root "scripts\migrations\20261029_e4_order_close_reason.sql"),
  (Join-Path $root "scripts\migrations\20261028_support_ticket_rbac_retirement.sql")
  (Join-Path $root "scripts\migrations\20261028_f5_commission_key_split.sql")
  (Join-Path $root "scripts\local\20261028_compute_points.sql")
  (Join-Path $root "scripts\migrations\20261029_app_profile_change_interval.sql")
  (Join-Path $root "scripts\migrations\20261029_h4_retire_legacy_events.sql")
  (Join-Path $root "scripts\migrations\20261029_trust_documents.sql")
  (Join-Path $root "scripts\migrations\20261029_l6_trust_document_routes.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_i4_trust_sections.sql"),
  (Join-Path $root "scripts\migrations\20261029_i4_trust_centre_initial_copy.sql")
  # First-batch business facts and native push receipts remain separate from inbox delivery.
  (Join-Path $root "scripts\migrations\20261029_business_notifications.sql")
  (Join-Path $root "scripts\migrations\20261029_native_push_transport.sql")
  (Join-Path $root "scripts\migrations\20261030_test_cloud_bge_execution.sql")
  (Join-Path $root "scripts\migrations\20261030_test_cloud_fleet_binding.sql")
  (Join-Path $root "scripts\migrations\20261030_test_cloud_legacy_admission.sql")
  (Join-Path $root "scripts\migrations\20261030_native_push_direct_providers.sql")
  (Join-Path $root "scripts\migrations\20261123_native_push_test_nova.sql")
  (Join-Path $root "scripts\migrations\20261123_test_ios_update_push.sql")
  (Join-Path $root "scripts\migrations\20261030_business_notification_session_indexes.sql")
  (Join-Path $root "scripts\migrations\20261030_payment_password.sql")
  (Join-Path $root "scripts\migrations\20261125_b95_payment_password_change_proof.sql")
  (Join-Path $root "scripts\migrations\20261031_l6_payment_password_route.sql")
  (Join-Path $root "scripts\migrations\20261031_payment_password_permissions.sql")
  # The schema baseline already owns nx_order.activation_status on both local paths.
  # Existing orders keep their consumed-stock default before current checkout reads.
  (Join-Path $root "scripts\migrations\20261031_order_inventory_reservation.sql")
  (Join-Path $root "scripts\migrations\20261031_purchase_direct_payments.sql")
  (Join-Path $root "scripts\migrations\20261104_purchase_payment_policy_permission.sql")
  # Network-aware Cregis readers require the earlier deposit and direct-payment tables.
  # This adds schema/pool state only; enabling ERC20 still requires explicit configuration.
  (Join-Path $root "scripts\migrations\20261031_z_cregis_erc20_network.sql")
  (Join-Path $root "scripts\migrations\20261107_cregis_network_switches.sql")
  (Join-Path $root "scripts\migrations\20261108_cregis_trc20_network.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_cregis_deployment_config.sql")
  # Empty databases need the funds-preparation tables before the ERC20 ALTER.
  (Join-Path $root "scripts\migrations\20261119_cregis_00_funds_preparation_schema.sql")
  (Join-Path $root "scripts\migrations\20261119_cregis_erc20_funds_preparation.sql")
  (Join-Path $root "scripts\migrations\20261031_test_cloud_request_journal.sql")
  (Join-Path $root "scripts\migrations\20261107_test_cloud_request_id_forward.sql")
  # The unresolved-request index depends on the journal table above.
  (Join-Path $root "scripts\migrations\20261101_compute_v2_resource_index.sql")
  # Shared device readers need this evidence table; the migration writes no TEST incident data.
  (Join-Path $root "scripts\migrations\20261101_test_cloud_zero_credit_resolution.sql")
  (Join-Path $root "scripts\migrations\20260916_l6_withdrawal_method_route.sql")
  (Join-Path $root "scripts\migrations\20261101_l6_active_route_reconciliation.sql")
  (Join-Path $root "scripts\migrations\20261101_uvt_legacy_asset_migration.sql")
  (Join-Path $root "scripts\migrations\20261101_vrank_bootstrap.sql")
  (Join-Path $root "scripts\migrations\20261101_purchase_payment_deadlines.sql")
  (Join-Path $root "scripts\migrations\20261121_purchase_quota_holds.sql")
  (Join-Path $root "scripts\migrations\20261101_checkout_order_id_revision_forward.sql")
  (Join-Path $root "scripts\migrations\20261101_l6_retired_kyc_tracking.sql")
  (Join-Path $root "scripts\migrations\20261102_simulated_task_policy.sql")
  (Join-Path $root "scripts\migrations\20261102_simulated_task_policy_uvt_asset.sql")
  (Join-Path $root "scripts\migrations\20261102_simulated_task_runtime.sql"),
  (Join-Path $root "scripts\migrations\20261102_simulated_task_runtime_recent_read_index.sql")
  (Join-Path $root "scripts\migrations\20261116_simulated_task_home_live_index.sql")
  (Join-Path $root "scripts\migrations\20261103_english_rule_task_catalog.sql")
  # Seed missing E2 classes only, after the catalog tables exist on fresh installs.
  (Join-Path $root "scripts\seed_e2_task_pricing.sql")
  (Join-Path $root "scripts\migrations\20261103_retired_compute_read_views.sql")
  (Join-Path $root "scripts\migrations\20261103_retired_device_referral_read_view.sql")
  # Replay the pool-aware forward replacement; keep the historical cutover immutable.
  (Join-Path $root "scripts\migrations\20261109_task_class_pool_compat.sql")
  (Join-Path $root "scripts\migrations\20261109_device_monthly_target.sql")
  (Join-Path $root "scripts\migrations\20261109_sim_policy_epoch.sql")
  (Join-Path $root "scripts\migrations\20261109_task_pools.sql")
  (Join-Path $root "scripts\migrations\20261103_h9_globe_distribution.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_checkin_boost.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_commerce_trial.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_disclosure_defaults.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_disclosure_gates.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_legal_terms.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_quest_completion.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_registration.sql")
  (Join-Path $root "scripts\migrations\20261103_handoff_support.sql")
  (Join-Path $root "scripts\migrations\20261103_l6_promotion_detail.sql")
  (Join-Path $root "scripts\migrations\20261103_l6_export_grants.sql")
  (Join-Path $root "scripts\migrations\20261104_b26_content_translations.sql")
  (Join-Path $root "scripts\migrations\20261104_b26_messages.sql")
  (Join-Path $root "scripts\migrations\20261104_help_faq_neutral_rank_copy.sql")
  (Join-Path $root "scripts\migrations\20261104_h3_mission_neutral_name.sql")
  (Join-Path $root "scripts\migrations\20261104_console_menu_permission_neutral_names.sql")
  (Join-Path $root "scripts\migrations\20261104_console_page_catalog_remark_neutral_names.sql")
  (Join-Path $root "scripts\migrations\20261105_d2_preserve_review_reason.sql")
  (Join-Path $root "scripts\migrations\20261105_b0_snapshot_export_permission.sql")
  (Join-Path $root "scripts\migrations\20261106_h4_approval_command_capacity.sql"),
  (Join-Path $root "scripts\migrations\20261126_b103_a2_operator_role_capacity.sql"),
  (Join-Path $root "scripts\migrations\20261106_a4_app_event_registry_restore.sql"),
  (Join-Path $root "scripts\migrations\20261106_h2_discount_rate_percent.sql"),
  (Join-Path $root "scripts\migrations\20261106_h2_trial_deadline_snapshots.sql"),
  (Join-Path $root "scripts\migrations\20261106_g4_emission_item_rate_snapshot.sql"),
  (Join-Path $root "scripts\migrations\20261106_b32_user_daily_active.sql"),
  (Join-Path $root "scripts\migrations\20261106_b32_daily_flow_wallet_index.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_bi_dau.sql"),
  (Join-Path $root "scripts\migrations\20261125_bi11_dau_event_timestamp_property.sql"),
  (Join-Path $root "scripts\migrations\20261126_b121_tamper_server_finding.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_bi_registration_phase.sql"),
  (Join-Path $root "scripts\migrations\20261106_g2_queue_batch_event_fields.sql"),
  (Join-Path $root "scripts\migrations\20261106_g2_restore_queue_batch_event_fields.sql"),
  (Join-Path $root "scripts\migrations\20261106_zy_b31_menu_names_order.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_rbac_missing_codes.sql"),
  (Join-Path $root "scripts\migrations\20261106_zz_b30_role_scope.sql"),
  (Join-Path $root "scripts\migrations\20261106_zz_h5_tick_permission.sql"),
  (Join-Path $root "scripts\migrations\20261106_zzz_f5_export_permission.sql"),
  (Join-Path $root "scripts\migrations\20261106_zzzz_a6_role_remarks.sql"),
  (Join-Path $root "scripts\migrations\20261106_e4_refunded_device_tasks.sql"),
  (Join-Path $root "scripts\migrations\20261106_k1_last_success.sql"),
  (Join-Path $root "scripts\migrations\20261106_k1_retired_release_params.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_risk_defaults.sql"),
  (Join-Path $root "scripts\migrations\20261107_c2_impersonation_active_deadline.sql")
  (Join-Path $root "scripts\migrations\20261107_b35_withdrawal_review_route.sql")
  (Join-Path $root "scripts\migrations\20261107_be27_ambassador_materials.sql")
  (Join-Path $root "scripts\migrations\20261107_be27_ambassador_budget_grant.sql")
  (Join-Path $root "scripts\migrations\20261116_a1_be07_f4_review_command_key.sql")
  (Join-Path $root "scripts\migrations\20261108_b38_finance_rbac_scope.sql")
  (Join-Path $root "scripts\migrations\20261108_b38_unknown_operation_authority.sql")
  (Join-Path $root "scripts\migrations\20261108_b43_support_c3_scope.sql")
  (Join-Path $root "scripts\migrations\20261109_b37_order_refund_amount.sql")
  (Join-Path $root "scripts\migrations\20261109_b36_business_summary.sql")
  (Join-Path $root "scripts\migrations\20261109_b43_c2_account_reads_and_original_reason.sql")
  (Join-Path $root "scripts\migrations\20261109_i5_read_token_time_precision.sql")
  (Join-Path $root "scripts\migrations\20261109_rbac_replay_scope.sql")
  (Join-Path $root "scripts\migrations\20261109_rbac_wallet_pin_grants.sql")
  (Join-Path $root "scripts\migrations\20261109_phone_menu_visibility.sql")
  # App must be stopped before retiring the registry; the migration records a one-time marker.
  (Join-Path $root "scripts\migrations\20261109_datacenter_retirement.sql")
  # Normalize retained H4 asset aliases without replaying the historical prize-pool seed.
  (Join-Path $root "scripts\migrations\20261116_h4_wheel_reward_kind_uvt.sql"),
  # Clean known current display copy after legacy seeds; never create prize tiers
  # or rewrite published content versions and historical evidence.
  (Join-Path $root "scripts\migrations\20261116_bug426_current_uvt_display_names.sql"),
  # Fence stale J4 execution progress writes with the generation claimed by recovery.
  (Join-Path $root "scripts\migrations\20261116_j4_sop_execution_generation.sql"),
  # Generated nicknames are unique: rename existing duplicates, then add uk_user_nickname.
  (Join-Path $root "scripts\migrations\20261117_user_nickname_unique.sql"),
  # The H4 wheel award event registration is lost in DDL-only installs.
  # Restore it after the event governance structure and lifecycle closure above.
  (Join-Path $root "scripts\migrations\20261118_h4_wheel_award_event_registry.sql"),
  (Join-Path $root "scripts\migrations\20261118_bug456_legacy_spring_spin_status.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_wheel.sql"),
  (Join-Path $root "scripts\migrations\20261118_bug457_nova_social_wrapped_uvel_titles.sql"),
  (Join-Path $root "scripts\migrations\20261118_app_display_text_seed_names.sql"),
  # Repair legacy Nova copy without replaying the old matcher.
  (Join-Path $root "scripts\migrations\20261203_bug514_i2_nova_brand_trigger_copy.sql"),
  # Align nx_admin_menu stock display names with current navigation names.
  (Join-Path $root "scripts\migrations\20261119_a7_be02_menu_display_names.sql"),
  # Remove legacy admin menu nodes that never appear in the PC left navigation.
  (Join-Path $root "scripts\migrations\20261119_a7_be01_legacy_menu_removal.sql"),
  # F1 voucher clawback column + wallet negative-balance constraint (BUG-515/F1-BE-10).
  (Join-Path $root "scripts\migrations\20261119_f1_be04_voucher_redeemed_amount.sql"),
  (Join-Path $root "scripts\migrations\20261119_f1_be06_wallet_negative_clawback.sql"),
  # F1-BE-20: keep cumulative_deposit_usdt non-negative after the wallet CHECK rebuild.
  (Join-Path $root "scripts\migrations\20261119_f1_be20_wallet_cumulative_non_negative.sql"),
  (Join-Path $root "scripts\migrations\20261119_b53_product_series.sql"),
  # Restore only the I4/I5 grants the legacy-menu run deleted, proven by catalog
  # damage plus the same-run timestamp and no later A6 save (A7-BE-09). Runs once.
  # Supersedes the broad A7-BE-07 repair, which stays in source control as
  # delivered history and must not re-apply on every normal start.
  (Join-Path $root "scripts\migrations\20261119_a7_be09_restore_i4_i5_damage_proven.sql"),
  # E5 operator pause gets its own runtime state columns (E5-BE-19).
  (Join-Path $root "scripts\migrations\20261119_e5_be19_ops_pause_state.sql"),
  # Backfill only audit/event-proven operator pauses into the new state (E5-BE-20).
  (Join-Path $root "scripts\migrations\20261120_e5_be20_ops_pause_backfill.sql"),
  (Join-Path $root "scripts\migrations\20261205_b237_ops_pause_reason_capacity.sql"),
  # I5-BE-03: register exchange in the I5 disclosure-gate action catalog.
  (Join-Path $root "scripts\migrations\20261119_i5_be03_disclosure_gate_exchange.sql"),
  (Join-Path $root "scripts\migrations\20261120_b54_binary_platform_settlement.sql"),
  (Join-Path $root "scripts\migrations\20261120_b54_binary_platform_settlement_owner_index.sql"),
  (Join-Path $root "scripts\migrations\20261120_lc_market_team_payment.sql"),
  # BUG-521: rename the legacy default phone comparison label to English (one-shot).
  (Join-Path $root "scripts\migrations\20261120_e6_bug521_phone_label_english.sql"),
  # BUG-522: store E3 trade-in eligibility as stable codes (known legacy values only, one-shot).
  (Join-Path $root "scripts\migrations\20261120_e6_bug522_tradein_eligibility_codes.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_tradein_rules.sql")
  (Join-Path $root "scripts\migrations\20261124_e3_tradein_default_all.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_e3_capacity_defaults.sql")
  (Join-Path $root "scripts\migrations\20261101_compute_v2_task_policy.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_phone_tasks.sql")
  # B85 seeds empty DEVICE pools before LC2 so a fresh install has only the new catalog.
  (Join-Path $root "scripts\migrations\20261124_b85_device_task_catalog.sql")
  (Join-Path $root "scripts\migrations\20261121_lc2_catalog.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_a4_event_registry.sql")
  (Join-Path $root "scripts\migrations\20261127_e3_tradein_current_price_event.sql")
  (Join-Path $root "scripts\migrations\20261120_lc02_hdpay_withdrawal_schema.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_h9_launch_display.sql")
  (Join-Path $root "scripts\migrations\20261120_lc_h9_active_jobs_display.sql")
  (Join-Path $root "scripts\migrations\20261121_lc2_storage_timezone.sql")
  (Join-Path $root "scripts\migrations\20261124_b85_phone_task_duration.sql")
  (Join-Path $root "scripts\migrations\20261125_b86_phone_task_duration_tiers.sql")
  (Join-Path $root "scripts\migrations\20261126_h9_phone_catalog_created_at.sql")
  (Join-Path $root "scripts\migrations\20261128_b152_phone_task_rewards.sql")
  (Join-Path $root "scripts\migrations\20261121_lc2_fin.sql")
  (Join-Path $root "scripts\migrations\20261121_lc2_growth_team_rank_defaults.sql")
  (Join-Path $root "scripts\migrations\20261121_lc2_growth_team_support.sql")
  (Join-Path $root "scripts\migrations\20261124_bug698_h8_epoch_policy.sql")
  (Join-Path $root "scripts\migrations\20261123_lc3_support_cap_unlimited.sql")
  (Join-Path $root "scripts\migrations\20261123_lc3_help_center_faq.sql")
  (Join-Path $root "scripts\migrations\20261122_app_update_policy.sql")
  (Join-Path $root "scripts\migrations\20261122_app_update_resource.sql")
  # B66: publish the UVT hero for the nexNarrative version that still carries the July seed.
  # Runs last so an operator-published version (or the fresh-install draft) stays authoritative.
  (Join-Path $root "scripts\migrations\20261122_b66_uvt_trust_hero.sql")
  (Join-Path $root "scripts\migrations\20261123_b70_product_tagline_translations.sql")
  (Join-Path $root "scripts\migrations\20261125_b97_product_store_display_controls.sql")
  (Join-Path $root "scripts\migrations\20261127_e1_storefront_sort_order.sql")
  (Join-Path $root "scripts\migrations\20261127_b138_e1_sku_numbering.sql")
  (Join-Path $root "scripts\migrations\20261129_e1_catalog_product_series.sql")
  (Join-Path $root "scripts\migrations\20261128_b140_test_wallet_reset_proof.sql")
  (Join-Path $root "scripts\migrations\20261123_device_slot_replacement.sql")
  (Join-Path $root "scripts\migrations\20261123_purchase_device_placement.sql")
  (Join-Path $root "scripts\migrations\20261124_purchase_payment_refund_closeout.sql")
  (Join-Path $root "scripts\migrations\20261125_b90_trial_purchase_options.sql")
  (Join-Path $root "scripts\migrations\20261127_b125_trial_purchase_option_pricing.sql")
  (Join-Path $root "scripts\migrations\20261124_bug663_retire_duplicate_wheel_seed.sql")
  (Join-Path $root "scripts\migrations\20261124_b81_order_user_hide.sql")
  (Join-Path $root "scripts\migrations\20261124_b83_purchase_rank.sql")
  (Join-Path $root "scripts\migrations\20261125_b87_vrank_salary.sql")
  (Join-Path $root "scripts\migrations\20261124_ios_phone_binding_recovery.sql")
  (Join-Path $root "scripts\migrations\20261123_b79_earning_push_preference.sql")
  (Join-Path $root "scripts\migrations\20261123_b79_native_push_earning_capability.sql")
  # B79: register the one-time earning cutover and retire the dailySummary channel once.
  (Join-Path $root "scripts\migrations\20261124_b79_earning_notifications.sql")
  (Join-Path $root "scripts\migrations\20261124_b79_earning_push.sql")
  (Join-Path $root "scripts\migrations\20261124_b79_earning_push_notification_index.sql")
  (Join-Path $root "scripts\migrations\20261124_d5_min_withdrawal.sql"),
  (Join-Path $root "scripts\migrations\20261127_b142_finance_launch_defaults.sql")
  (Join-Path $root "scripts\migrations\20261204_b142_vietqr_wallet_minimum.sql")
  (Join-Path $root "scripts\migrations\20261204_purchase_allpay_provider.sql")
  (Join-Path $root "scripts\migrations\20261204_b223_cregis_emergency_provenance.sql")
  (Join-Path $root "scripts\migrations\20261204_allpay_bank_payout_provider.sql")
  (Join-Path $root "scripts\migrations\20261204_b224_registration_invite_requirement.sql")
  (Join-Path $root "scripts\migrations\20261204_b225_referral_reward_timing.sql")
  (Join-Path $root "scripts\migrations\20261204_b226_support_strong_reminder.sql")
  (Join-Path $root "scripts\migrations\20261204_b231_compute_v2_admin_cancellation.sql")
  (Join-Path $root "scripts\migrations\20261130_d6_buy_spread_ceiling.sql")
  (Join-Path $root "scripts\migrations\20261130_b154_learning_reward_range.sql")
  (Join-Path $root "scripts\migrations\20261130_learning_reward_range_default_1_200.sql")
  (Join-Path $root "scripts\migrations\20261201_b161_business_notification_copy.sql")
  (Join-Path $root "scripts\migrations\20261201_b166_sponsor_change.sql")
  (Join-Path $root "scripts\migrations\20261201_b170_disclosure_publication_time.sql")
  (Join-Path $root "scripts\migrations\20261127_d5_small_amount_launch_default.sql")
  (Join-Path $root "scripts\migrations\20261127_h3_quest_claim_reward_tier_event.sql")
  (Join-Path $root "scripts\migrations\20261127_b147_withdrawal_compliance_threshold_event.sql")
  (Join-Path $root "scripts\migrations\20261124_h1_compliance_threshold.sql")
  (Join-Path $root "scripts\migrations\20261124_d5_payout_address_protection.sql")
  # B80-BE-06: M performance export permissions and task/token tables.
  (Join-Path $root "scripts\migrations\20261124_b80_performance_exports.sql")
  (Join-Path $root "scripts\migrations\20261124_b80_performance_coverage.sql")
  (Join-Path $root "scripts\migrations\20261124_b80_performance_z_export_employment.sql")
  (Join-Path $root "scripts\migrations\20261201_b173_retire_export_approval.sql")
  (Join-Path $root "scripts\migrations\20261201_b176_streak_power_up_english.sql")
  (Join-Path $root "scripts\migrations\20261201_cregis_address_resolution.sql")
  (Join-Path $root "scripts\migrations\20261202_d2_indefinite_freeze_event_schema.sql")
  (Join-Path $root "scripts\migrations\20261202_b180_export_masking_event.sql")
  (Join-Path $root "scripts\migrations\20261202_b189_cregis_risk_alert_chain_fields.sql")
  (Join-Path $root "scripts\migrations\20261203_b204_performance_export_menu.sql")
  (Join-Path $root "scripts\migrations\20261203_b209_d8_menu.sql")
  # Repair catalog rows that still carry the original eight-menu removal markers.
  (Join-Path $root "scripts\migrations\20261203_bug514_a7_legacy_permission_recovery.sql")
  (Join-Path $root "scripts\migrations\20261203_bug514_i4_i5_permission_menu.sql")
  (Join-Path $root "scripts\migrations\20261203_b214_h8_auto_settlement.sql")
  (Join-Path $root "scripts\migrations\20261203_b217_withdrawal_address_lookup.sql")
  (Join-Path $root "scripts\migrations\20261205_g2_exchange_fee_accounts.sql"),
  (Join-Path $root "scripts\migrations\20261205_b235_withdrawal_attempt_no.sql")
  (Join-Path $root "scripts\migrations\20261205_b235_cregis_provider_attempts.sql")
  (Join-Path $root "scripts\migrations\20261205_b235_cregis_callback_attempt.sql")
  (Join-Path $root "scripts\migrations\20261205_b235_withdrawal_settlement_event_attempt.sql")
  (Join-Path $root "scripts\migrations\20261205_b239_d2_late_conflict_review.sql")
  (Join-Path $root "scripts\migrations\20261205_b242_cregis_deposit_outcomes.sql")
  (Join-Path $root "scripts\migrations\20261205_b246_bank_withdrawal_refund_schema.sql")
  (Join-Path $root "scripts\migrations\20261205_b252_cregis_refund_dispatch_holds.sql")
  (Join-Path $root "scripts\migrations\20261207_b254_customer_phone_permission.sql")
  (Join-Path $root "scripts\migrations\20261207_b256_robot_accounts.sql")
  (Join-Path $root "scripts\migrations\20261207_b256_robot_ambassador_applications.sql")
  (Join-Path $root "scripts\migrations\20261207_b256_robot_avatar.sql")
  (Join-Path $root "scripts\migrations\20261207_b262_daily_report.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_app_otp_limits.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_earning_recovery.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_account_content.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_growth_team.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_notification_preferences.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_notification_inbox.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_support_watermarks.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_exchange.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_points.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_two_factor.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_quests.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_learning.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_referral.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_wheel_vouchers.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_raffle.sql")
  (Join-Path $root "scripts\migrations\20261208_b256_robot_phase2_events.sql")
  (Join-Path $root "scripts\migrations\20261209_b265_client_reporting.sql")
  (Join-Path $root "scripts\migrations\20261209_b265_l7_rbac.sql")
  (Join-Path $root "scripts\migrations\20261209_b264_allpay_bank_selection.sql")
  (Join-Path $root "scripts\migrations\20261210_b276_ios_native_chrome.sql")
  (Join-Path $root "scripts\migrations\20261210_b277_notification_deleted.sql")
  (Join-Path $root "scripts\migrations\20261210_b278_market_default_off.sql")
  (Join-Path $root "scripts\migrations\20261214_b284_cregis_credit_audit_cursor.sql")
  (Join-Path $root "scripts\migrations\20261214_support_customer_team_read.sql")
  (Join-Path $root "scripts\migrations\20261215_b283_cregis_dust_cid.sql")
  (Join-Path $root "scripts\migrations\20261216_b301_ledger_inbound_proof.sql")
  (Join-Path $root "scripts\migrations\20261218_b330_score_queue.sql")
  (Join-Path $root "scripts\migrations\20261218_b331_reporting.sql")
  (Join-Path $root "scripts\migrations\20261218_b334_nova_runtime.sql")
  (Join-Path $root "scripts\migrations\20261218_b336_time_indexes.sql")
  (Join-Path $root "scripts\migrations\20261218_b320_admin_alias.sql")
)

# Retirement invariant: the normal dev/prod startup chain can apply canonical
# prerequisites only. Historical isolated-rail migrations remain in source
# control for forensic restore, but adding one back here is a hard failure.
$retiredEnvironmentName = -join ([char[]](83,65,78,68,66,79,88))
$retiredRailMigrations = $migrations | Where-Object {
  [IO.Path]::GetFileName($_).IndexOf($retiredEnvironmentName, [StringComparison]::OrdinalIgnoreCase) -ge 0
}
if ($retiredRailMigrations.Count -ne 0) {
  throw "Retired isolated-rail migrations cannot run during normal startup: $($retiredRailMigrations -join ', ')"
}

if (-not $JdbcUrl.StartsWith("jdbc:mysql://", [System.StringComparison]::OrdinalIgnoreCase)) {
  throw "Only jdbc:mysql URLs are supported by this controlled migration runner."
}
$databaseUri = [Uri]$JdbcUrl.Substring(5)
$database = $databaseUri.AbsolutePath.Trim('/')
if ([string]::IsNullOrWhiteSpace($database)) {
  throw "The JDBC URL must include a database name."
}
$port = if ($databaseUri.IsDefaultPort) { 3306 } else { $databaseUri.Port }

if ($WhatIfPreference) {
  [pscustomobject]@{
    Migrations = $migrations
    Host = $databaseUri.Host
    Port = $port
    Database = $database
    Action = "Would apply the required idempotent startup migrations before backend startup."
  }
  return
}

if (-not (Test-Path -LiteralPath $MySql)) {
  throw "MySQL executable not found: $MySql"
}
if ([string]::IsNullOrWhiteSpace($Password)) {
  throw "NEXION_DB_PASSWORD is required to apply startup schema migrations."
}
foreach ($migration in $migrations) {
  if (-not (Test-Path -LiteralPath $migration)) {
    throw "Required startup migration is missing: $migration"
  }
}
if (-not $PSCmdlet.ShouldProcess("$($databaseUri.Host):$port/$database", "apply required startup schema migrations")) {
  return
}

$previousMySqlPassword = $env:MYSQL_PWD
Push-Location -LiteralPath $root.Path
try {
  $env:MYSQL_PWD = $Password
  $mysqlArgs = @('--default-character-set=utf8mb4', '--protocol=tcp',
    "--init-command=SET SESSION time_zone = '$($databaseEnvironment.StorageOffset)'",
    '-h', $databaseUri.Host, '-P', $port, '-u', $Username, $database)
  # S3 may require adjudication of legacy assignments; never apply it automatically.
  # Inspect actual columns so an equivalent schema without its old marker is still accepted.
  $supportOwnerPreflightSql = Get-Content -LiteralPath (Join-Path $PSScriptRoot "support_ticket_owner_preflight.sql") -Raw
  $supportBindingSchema = & $MySql @mysqlArgs -N -B -e $supportOwnerPreflightSql
  if ($LASTEXITCODE -ne 0 -or (@($supportBindingSchema) -join "`n").Trim() -ne "READY") {
    throw "Support ticket ownership requires the S3 binding schema before startup migrations. $supportBindingSchema. Follow docs/HANDOFF-support-s3.md and review/apply scripts/migrations/20260929_support_binding_s3.sql first; startup does not automatically resolve legacy assignment conflicts."
  }
  # Repo-relative paths (Push-Location above) keep this single -e argument under the Windows command-line limit.
  $rootPrefix = $root.Path.TrimEnd('\', '/')
  # Refuse the nickname migration before its UPDATE when final names collide with
  # existing names or with each other. This is read-only; the operator resolves
  # the listed rows and retries the controlled startup.
  $nicknameTable = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user';"
  if ($LASTEXITCODE -ne 0) { throw 'Could not inspect nx_user before nickname migration.' }
  if ((@($nicknameTable) -join "`n").Trim() -ne '0') {
    $nicknameSql = @'
WITH ranked AS (
  SELECT id, nickname AS original_nickname, is_deleted, created_at,
         ROW_NUMBER() OVER (PARTITION BY nickname ORDER BY is_deleted, created_at, id) AS holder_rank
    FROM nx_user
), final_names AS (
  SELECT id, original_nickname,
         CONVERT(CASE WHEN holder_rank = 1 THEN original_nickname
                      ELSE CONCAT(LEFT(original_nickname, 50), '-', CONV(id, 10, 36)) END
                 USING utf8mb4) COLLATE utf8mb4_0900_ai_ci AS target_nickname
    FROM ranked
), conflicts AS (
  SELECT target_nickname FROM final_names
   GROUP BY target_nickname HAVING COUNT(*) > 1
)
SELECT f.id, f.original_nickname, f.target_nickname
  FROM final_names f JOIN conflicts c ON f.target_nickname = c.target_nickname
 ORDER BY f.target_nickname, f.id;
'@
    $nicknameConflicts = & $MySql @mysqlArgs -N -B -e $nicknameSql
    if ($LASTEXITCODE -ne 0) { throw 'Could not inspect nickname migration conflicts.' }
    if ((@($nicknameConflicts) -join "`n").Trim().Length -gt 0) {
      throw "Nickname migration conflicts must be resolved manually before startup (id, original, target): $((@($nicknameConflicts) -join '; '))."
    }
  }
  $runMigrations = {
    param($batch)
    $sources = ($batch | ForEach-Object { "source $($_.Substring($rootPrefix.Length + 1).Replace('\', '/'));" }) -join "`n"
    & $MySql @mysqlArgs -e $sources
    if ($LASTEXITCODE -ne 0) {
      throw "Required startup schema migration failed with mysql exit code $LASTEXITCODE. Backend startup has been stopped."
    }
  }
  $numberedCatalog = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(*) FROM nx_config_item WHERE config_key='E.catalog.b140.numbered' AND config_value='true' AND is_deleted=0;"
  if ($LASTEXITCODE -ne 0) { throw 'Could not inspect the catalog numbering state.' }
  if ($numberedCatalog -eq '1') {
    # Both legacy schema migrations were required before B140. Their data steps
    # would refill intentionally empty E6 and H3 storefront targets with old IDs.
    $migrations = @($migrations | Where-Object {
      [IO.Path]::GetFileName($_) -notin '20261119_b53_product_series.sql', '20260901_h3_mission_presentation_config.sql'
    })
  }
  $readerModeSql = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'local/support_fund_reader_replay.sql')
  $walletScale = & $MySql @mysqlArgs -N -B -e "SELECT NUMERIC_SCALE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_user_wallet' AND COLUMN_NAME='usdt_available';"
  if ($LASTEXITCODE -ne 0) {
    throw 'Could not inspect the local wallet precision.'
  }
  if ($walletScale -eq '8') {
    $migrations = @($migrations | Where-Object {
      [IO.Path]::GetFileName($_) -notin '20261011_support_fund_journal.sql', '20261011_support_fund_schema_reader.sql'
    })
    $readerMode = 'ARCHIVE'
  } else {
    $readerMode = & $MySql @mysqlArgs -N -B -e $readerModeSql
  }
  if ($LASTEXITCODE -ne 0 -or $readerMode -notin 'ARCHIVE','UPGRADE') {
    throw 'Could not inspect the local support funds reader.'
  }
  if ($readerMode -eq 'UPGRADE') {
    $readerIndex = [Array]::IndexOf($migrations, (Join-Path $PSScriptRoot 'migrations\20261011_support_fund_schema_reader.sql'))
    if ($readerIndex -lt 1) { throw 'Missing support reader in startup migration order.' }
    & $runMigrations $migrations[0..($readerIndex-1)]
    & python -B (Join-Path $PSScriptRoot 'local/retire_h4_support_reader.py') $MySql @mysqlArgs
    if ($LASTEXITCODE -ne 0) { throw 'Could not restore the four-wallet support reader and its original grants.' }
    & $runMigrations $migrations[($readerIndex+1)..($migrations.Count-1)]
  } else {
    & $runMigrations $migrations
  }
  Write-Host "Support schema installed. After the API starts, run scripts/manual_migrations/20261009_support_rules_unconfigured_upgrade.ps1 with an authorized administrator, saved operation ID and proof file. Installation is not ready until that command reads back LIMITED/UNLIMITED; it preserves existing explicit configuration and never creates a missing row."

  $fundsReady = & $MySql @mysqlArgs -N -B -e 'SELECT nx_support_fund_schema_ready_v1();'
  if ($LASTEXITCODE -ne 0 -or (@($fundsReady) -join "`n").Trim() -ne '1') {
    throw 'Support funds reader is not ready after startup migrations.'
  }

  $databaseSqlLiteral = $database.Replace("'", "''")
  $withdrawalOrderColumns = @(
    'id', 'user_id', 'withdrawal_no', 'asset', 'chain', 'amount', 'fee', 'target_address', 'status',
    'd2_idempotency_key', 'd2_version', 'd2_hold_until', 'd5_payout_due_at', 'd5_payout_attempt_no', 'd2_penalty_fee_rate',
    'd2_gross_fee', 'd2_nex_burned', 'd2_network_fee_rate', 'd2_network_fee_min', 'd2_network_fee_max',
    'd2_network_fee', 'd2_nex_fee_offset_rate', 'd2_fee_waived', 'd2_actual_fee', 'd2_net_receive',
    'd5_policy_version', 'd5_use_nex_fee_offset', 'd2_lifecycle_owner', 'd2_freeze_period',
    'd2_routing_priority', 'd2_submission_risk_route', 'd2_k3_risk_route', 'd2_k4_risk_score', 'd2_k4_model_version', 'd2_k4_as_of',
    'd2_k4_band_low_max', 'd2_k4_band_high_min', 'd2_k4_auto_escalate_score', 'failure_reason',
    'd2_previous_status', 'd2_pre_freeze_reason', 'terminal_reason', 'retriable', 'created_at', 'updated_at', 'is_deleted'
  )
  $withdrawalOrderColumnSql = ($withdrawalOrderColumns | ForEach-Object { "'$_'" }) -join ','
  $requiredWithdrawalColumnCount = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_withdrawal_order' AND COLUMN_NAME IN ($withdrawalOrderColumnSql);"
  if ($LASTEXITCODE -ne 0 -or (@($requiredWithdrawalColumnCount) -join "`n").Trim() -ne [string]$withdrawalOrderColumns.Count) {
    throw "Withdrawal order schema startup postcondition failed: all $($withdrawalOrderColumns.Count) required columns must exist. Apply the controlled startup prerequisites, including 20261015_withdrawal_order_schema_readiness.sql, 20261105_d2_preserve_review_reason.sql, 20261107_b35_withdrawal_review_route.sql and 20261205_b235_withdrawal_attempt_no.sql. Backend startup has been stopped."
  }
  $requiredQuoteExpiryColumnCount = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='nx_bank_payout_quote_expiry' AND COLUMN_NAME IN ('quote_no','expired_at');"
  if ($LASTEXITCODE -ne 0 -or (@($requiredQuoteExpiryColumnCount) -join "`n").Trim() -ne "2") {
    throw "Withdrawal quote expiry schema startup postcondition failed: quote_no and expired_at are required. Apply scripts/migrations/20260916_bank_beneficiary_verification.sql. Backend startup has been stopped."
  }

  # INSERT IGNORE keeps operator-owned versions immutable. Pair it with an
  # explicit postcondition so a conflicting draft/revoked v6 cannot be
  # silently mistaken for a usable production publication.
  $requiredLegalTermsLocaleCount = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(DISTINCT locale) FROM nx_legal_terms_version WHERE locale IN ('vi','zh','en') AND jurisdiction='GLOBAL' AND status='PUBLISHED' AND is_deleted=0 AND JSON_LENGTH(sections_json) >= 1 AND NOT (locale='en' AND version_label='v4' AND title='Nexion Acceptance Terms seven-closures-20260817 post-fix-v4' AND summary='QA acceptance fixture') AND NOT (version_label='v5' AND last_operator='migration:formal-terms-v5');"
  if ($LASTEXITCODE -ne 0 -or $requiredLegalTermsLocaleCount.Trim() -ne "3") {
    throw "Legal terms startup postcondition failed: published vi, zh, and en production terms are required. Backend startup has been stopped."
  }

  $requiredIndexCount = & $MySql @mysqlArgs -N -B -e "SELECT COUNT(*) FROM (SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS indexed_columns FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = '$databaseSqlLiteral' AND TABLE_NAME = 'nx_admin_idempotency_record' AND INDEX_NAME IN ('idx_admin_idem_status_expires_deleted', 'idx_admin_idem_expiry_claim') GROUP BY INDEX_NAME) actual WHERE (INDEX_NAME = 'idx_admin_idem_status_expires_deleted' AND indexed_columns = 'status,expires_at,is_deleted') OR (INDEX_NAME = 'idx_admin_idem_expiry_claim' AND indexed_columns = 'status,is_deleted,expires_at,id');"
  if ($LASTEXITCODE -ne 0 -or $requiredIndexCount.Trim() -ne "2") {
    throw "Both required idempotency expiry-recovery indexes with their exact column order must exist after migrations. Backend startup has been stopped."
  }
} finally {
  if ($null -eq $previousMySqlPassword) {
    Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue
  } else {
    $env:MYSQL_PWD = $previousMySqlPassword
  }
  Pop-Location
}
