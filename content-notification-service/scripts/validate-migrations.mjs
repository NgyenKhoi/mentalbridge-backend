import assert from 'node:assert/strict';
import { readdir, readFile } from 'node:fs/promises';

const migrationDirectory = new URL('../migrations/', import.meta.url);
const migrationNames = (await readdir(migrationDirectory))
  .filter((name) => /^\d+_.+\.sql$/.test(name))
  .sort((left, right) => left.localeCompare(right, 'en', { numeric: true }));
const migrations = new Map(
  await Promise.all(
    migrationNames.map(async (name) => [
      name,
      await readFile(new URL(name, migrationDirectory), 'utf8'),
    ]),
  ),
);
const requiredMigration = (name) => {
  const sql = migrations.get(name);
  assert.ok(sql, `Missing owner migration ${name}`);
  return sql;
};

const baseline = requiredMigration('1_initial_schema.sql');
const hotlineRemoval = requiredMigration('2_remove_hotline_catalogue.sql');
const reviewProvenance = requiredMigration('3_add_review_provenance_fields.sql');
const legacyIdempotency = requiredMigration('4_add_idempotency_key.sql');
const commandRecords = requiredMigration('5_add_resource_command_records.sql');
const resourceEligibility = requiredMigration('6_add_resource_eligibility_v1.sql');
const safetyDirectory = requiredMigration('7_add_safety_directory.sql');
const safetyDirectoryAreaAlias = requiredMigration('8_add_safety_directory_area_alias.sql');
const safetyDirectoryCoordinates = requiredMigration('35_add_safety_directory_coordinates.sql');
assert.match(safetyDirectoryCoordinates, /ADD COLUMN latitude numeric\(8,5\)/);
assert.match(safetyDirectoryCoordinates, /ADD COLUMN longitude numeric\(8,5\)/);
assert.match(safetyDirectoryCoordinates, /ck_safety_directory_location_pair/);
assert.match(safetyDirectoryCoordinates, /latitude BETWEEN -90 AND 90/);
assert.match(safetyDirectoryCoordinates, /longitude BETWEEN -180 AND 180/);
const coordinateSeed = await readFile(
  new URL('../migrations/review1/14_seed_safety_directory_coordinates.sql', import.meta.url),
  'utf8',
);
assert.match(coordinateSeed, /entry.latitude IS NULL\s+AND entry.longitude IS NULL/);
assert.match(coordinateSeed, /active = false/);
assert.doesNotMatch(coordinateSeed, /79-bvtt-hcm-co-so-4/);
const resourceSourceProvenance = requiredMigration('9_add_resource_source_provenance.sql');
const notificationPreferences = requiredMigration('10_persist_notification_preferences.sql');
const notificationInbox = requiredMigration('11_persist_notification_inbox.sql');
const journalEmotionNotificationKinds = requiredMigration(
  '12_add_journal_emotion_notification_kinds.sql',
);
const resourceDailyProgress = requiredMigration('13_add_resource_daily_progress.sql');
const resourceRewardVisibility = requiredMigration('20_add_resource_reward_visibility.sql');
const resourceEngagement = requiredMigration('21_persist_resource_engagement.sql');
const achievementPreference = requiredMigration('22_add_private_achievement_preference.sql');
const appointmentEmailReminders = requiredMigration('17_add_appointment_email_reminders.sql');
const communityInteractionNotifications = requiredMigration(
  '18_add_community_interaction_notifications.sql',
);
const specialistNotificationPreferences = requiredMigration(
  '24_add_specialist_notification_preferences.sql',
);
const nativePushDelivery = requiredMigration('28_add_native_push_delivery.sql');
const hardenedNativePushDelivery = requiredMigration('29_harden_native_push_delivery.sql');
const specialistLiveOutbox = requiredMigration('31_add_specialist_notification_live_outbox.sql');
const dailyReminderTime = requiredMigration(
  '32_add_daily_reminder_time_and_support_plan_reminder.sql',
);
const review1Seed = await readFile(
  new URL('../migrations/review1/1_seed_review1_controlled_resource.sql', import.meta.url),
  'utf8',
);
const initialEligibility = await readFile(
  new URL('../migrations/review1/2_publish_initial_resource_eligibility.sql', import.meta.url),
  'utf8',
);
const safetyDirectoryDemo = await readFile(
  new URL('../migrations/review1/3_seed_safety_directory_controlled_demo.sql', import.meta.url),
  'utf8',
);
const safetyDirectoryAreaAliases = await readFile(
  new URL('../migrations/review1/5_seed_safety_directory_area_aliases.sql', import.meta.url),
  'utf8',
);
const reviewedResourceCatalogue = await readFile(
  new URL('../migrations/review1/6_seed_mb556_reviewed_resource_catalogue.sql', import.meta.url),
  'utf8',
);
const controlledDemoFixture = JSON.parse(
  await readFile(
    new URL(
      '../../contracts/fixtures/content/resource-eligibility-v1-controlled-demo.json',
      import.meta.url,
    ),
    'utf8',
  ),
);

for (const [name, sql] of migrations) {
  assert.match(sql, /^-- Up Migration/m, `${name} must declare its direction`);
  assert.doesNotMatch(sql, /CREATE DATABASE|CREATE SCHEMA/i, `${name} must stay owner-scoped`);
}

for (const table of ['resource', 'notification_preference', 'notification']) {
  assert.match(baseline, new RegExp(`CREATE TABLE IF NOT EXISTS ${table}\\b`));
}

assert.match(baseline, /CREATE TABLE IF NOT EXISTS hotline\b/);
assert.match(hotlineRemoval, /^-- Up Migration/m);
assert.match(hotlineRemoval, /DROP TABLE IF EXISTS hotline\b/);
assert.match(reviewProvenance, /ck_resource_published_requires_review\b/);
assert.match(legacyIdempotency, /ADD COLUMN idempotency_key\b/);
assert.match(commandRecords, /CREATE TABLE resource_idempotency_record\b/);
assert.match(commandRecords, /PRIMARY KEY \(actor_id, operation, idempotency_key\)/);
assert.match(commandRecords, /CREATE TABLE resource_audit_event\b/);
assert.match(specialistNotificationPreferences, /ADD COLUMN owner_type\b/);
assert.match(specialistNotificationPreferences, /ck_specialist_notification_preference_scope\b/);
assert.match(specialistNotificationPreferences, /OPEN_SPECIALIST_APPOINTMENTS/);
assert.match(nativePushDelivery, /CREATE TABLE push_device_registration\b/);
assert.match(nativePushDelivery, /CREATE TABLE push_delivery_attempt\b/);
assert.match(nativePushDelivery, /uq_push_device_active_token\b/);
assert.match(nativePushDelivery, /provider_token_ciphertext\b/);
assert.match(
  nativePushDelivery,
  /state IN \('PENDING', 'PROCESSING', 'ACCEPTED', 'FAILED', 'SUPPRESSED', 'UNKNOWN'\)/,
);
assert.match(hardenedNativePushDelivery, /uq_push_device_active_installation\b/);
assert.match(hardenedNativePushDelivery, /ADD COLUMN receipt_attempt_count\b/);
assert.match(hardenedNativePushDelivery, /ADD COLUMN delivery_eligible_from_at\b/);
assert.match(hardenedNativePushDelivery, /'CONFIRMED'/);
assert.match(hardenedNativePushDelivery, /CREATE TABLE push_device_command_rate_limit\b/);
assert.match(specialistLiveOutbox, /CREATE TABLE specialist_notification_live_outbox\b/);
assert.match(
  specialistLiveOutbox,
  /notification_id uuid NOT NULL UNIQUE REFERENCES notification\(id\)/,
);
assert.match(specialistLiveOutbox, /state IN \('PENDING', 'PUBLISHED', 'SUPPRESSED', 'FAILED'\)/);
assert.match(specialistLiveOutbox, /attempt_count BETWEEN 0 AND 5/);
assert.match(
  specialistLiveOutbox,
  /CREATE TRIGGER specialist_notification_live_identity_immutable/,
);
assert.doesNotMatch(specialistLiveOutbox, /INSERT INTO specialist_notification_live_outbox/i);
assert.match(dailyReminderTime, /daily_reminder_time time NOT NULL DEFAULT '20:00'/);
assert.match(
  dailyReminderTime,
  /group_support_plan_reminder_enabled boolean NOT NULL DEFAULT true/,
);
assert.match(dailyReminderTime, /'SUPPORT_PLAN_DAILY_REMINDER'/);
assert.match(dailyReminderTime, /'OPEN_SUPPORT_PLAN'\)\s+AND action_target_id IS NULL/);
for (const table of [
  'resource_eligibility_publication',
  'resource_eligibility_declaration',
  'resource_eligibility_withdrawal',
  'resource_eligibility_command_record',
]) {
  assert.match(resourceEligibility, new RegExp(`CREATE TABLE ${table}\\b`));
}
assert.match(resourceEligibility, /ck_resource_eligibility_domain_instrument\b/);
assert.match(resourceEligibility, /resource_eligibility_publication_immutable\b/);
assert.match(resourceEligibility, /uq_resource_eligibility_exact_version\b/);
assert.doesNotMatch(resourceEligibility, /ix_resource_eligibility_resolution\b/);
for (const table of [
  'safety_directory_entry',
  'safety_directory_coverage',
  'safety_directory_review_history',
  'safety_directory_command_record',
]) {
  assert.match(safetyDirectory, new RegExp(`CREATE TABLE ${table}\\b`));
}
assert.match(safetyDirectory, /ix_safety_directory_lookup/);
assert.doesNotMatch(safetyDirectory, /CREATE TABLE (?:IF NOT EXISTS )?hotline\b/i);
assert.match(review1Seed, /^-- Up Migration/m);
assert.match(review1Seed, /INSERT INTO resource\b/);
assert.match(review1Seed, /Bài thực hành thở chậm \(dữ liệu demo\)/);
assert.match(review1Seed, /ON CONFLICT \(id\) DO NOTHING/);
assert.doesNotMatch(review1Seed, /CREATE DATABASE|CREATE SCHEMA/i);
assert.match(initialEligibility, /^-- Up Migration/m);
assert.match(initialEligibility, /INSERT INTO resource_eligibility_publication\b/);
assert.match(initialEligibility, /INSERT INTO resource_eligibility_declaration\b/);
assert.match(
  initialEligibility,
  /ON CONFLICT \(resource_id, content_version, policy_version\) DO NOTHING/,
);
assert.match(
  initialEligibility,
  /controlled demo resource inventory differs from the reviewed eligibility ledger/,
);
assert.match(initialEligibility, /published demo eligibility differs from the reviewed matrix/);
assert.doesNotMatch(initialEligibility, /CREATE DATABASE|CREATE SCHEMA/i);
assert.match(safetyDirectoryDemo, /DEMO-NOT-DIALABLE/);
assert.match(safetyDirectoryDemo, /controlled-demo-safety-directory-v1/);
assert.match(safetyDirectoryDemo, /ON CONFLICT \(seed_key\) DO NOTHING/);
assert.match(safetyDirectoryDemo, /differs from the reviewed release/);
assert.doesNotMatch(safetyDirectoryDemo, /CREATE DATABASE|CREATE SCHEMA/i);
assert.match(safetyDirectoryAreaAlias, /CREATE TABLE safety_directory_area_alias\b/);
assert.match(safetyDirectoryAreaAlias, /uq_area_alias_text_normalised\b/);
assert.match(safetyDirectoryAreaAlias, /lower\(btrim\(alias_text\)\)/);
assert.match(safetyDirectoryAreaAlias, /ix_area_alias_lookup\b/);
assert.doesNotMatch(safetyDirectoryAreaAlias, /safety_directory_coverage/);
for (const column of [
  'source_organization',
  'source_title',
  'source_url',
  'source_review_note',
  'catalogue_visibility',
]) {
  assert.match(resourceSourceProvenance, new RegExp(`ADD COLUMN ${column}\\b`));
}
assert.match(resourceSourceProvenance, /ck_resource_published_source\b/);
assert.match(resourceSourceProvenance, /ck_resource_video_external_url\b/);
assert.match(resourceSourceProvenance, /youtube\\\.com\|youtu\\\.be/);
assert.match(
  notificationPreferences,
  /ALTER TABLE notification_preference RENAME TO notification_preference_legacy/,
);
assert.match(notificationPreferences, /PRIMARY KEY/);
assert.match(notificationPreferences, /channel_push_enabled/);
assert.match(notificationPreferences, /group_screening_reassessment_enabled/);
assert.match(notificationPreferences, /quiet_hours_start/);
assert.match(notificationPreferences, /time_zone/);
assert.match(notificationPreferences, /email_cadence/);
assert.match(notificationPreferences, /version bigint/);
assert.match(notificationInbox, /ADD COLUMN occurred_at\b/);
assert.match(notificationInbox, /ADD COLUMN source_identity\b/);
assert.match(notificationInbox, /uq_notification_recipient_source_identity/);
assert.match(notificationInbox, /ON notification \(recipient_id, source, source_identity\)/);
assert.match(notificationInbox, /ck_notification_action/);
assert.match(notificationInbox, /interval '90 days'/);
assert.match(notificationInbox, /ix_notification_recipient_inbox/);
assert.match(notificationInbox, /delivery_state = 'CANCELLED'[\s\S]*category = 'SAFETY'/);
for (const kind of [
  'JOURNAL_REMINDER',
  'EMOTION_CHECKIN_REMINDER',
  'JOURNAL_STREAK_MILESTONE',
  'EMOTION_STREAK_MILESTONE',
]) {
  assert.match(journalEmotionNotificationKinds, new RegExp(`'${kind}'`));
}
assert.match(resourceDailyProgress, /CREATE TABLE resource_daily_progress\b/);
assert.match(resourceDailyProgress, /PRIMARY KEY \(owner_id, resource_id, local_date\)/);
assert.match(resourceDailyProgress, /REFERENCES resource\(id\)/);
assert.match(resourceDailyProgress, /ck_resource_daily_progress_completion\b/);
assert.match(resourceDailyProgress, /ix_resource_daily_progress_owner_history\b/);
assert.match(resourceRewardVisibility, /CREATE TABLE resource_reward_preference\b/);
assert.match(resourceRewardVisibility, /PRIMARY KEY/);
assert.match(resourceRewardVisibility, /visibility_state IN \('VISIBLE', 'HIDDEN'\)/);
assert.match(achievementPreference, /CREATE TABLE achievement_preference\b/);
assert.match(achievementPreference, /PRIMARY KEY/);
assert.match(achievementPreference, /visibility_state IN \('VISIBLE', 'HIDDEN'\)/);
assert.match(resourceEngagement, /CREATE TABLE resource_bookmark\b/);
assert.match(resourceEngagement, /PRIMARY KEY \(owner_id, resource_id\)/);
assert.match(
  resourceEngagement,
  /REFERENCES resource_publication_snapshot\(resource_id, content_version\)/,
);
assert.match(resourceEngagement, /ADD COLUMN version bigint NOT NULL DEFAULT 0/);
assert.match(resourceEngagement, /ADD COLUMN resource_version bigint/);
assert.match(resourceEngagement, /ADD COLUMN self_confirmed_at timestamptz/);
assert.match(resourceEngagement, /publication\.published_at <= board\.created_at/);
assert.match(
  resourceEngagement,
  /DELETE FROM resource_weekly_bingo_item[\s\S]*WHERE resource_version IS NULL/,
);
assert.match(appointmentEmailReminders, /email_appointment_reminders_enabled\b/);
assert.match(appointmentEmailReminders, /CREATE TABLE appointment_email_reminder\b/);
assert.match(appointmentEmailReminders, /uq_appointment_email_reminder_identity\b/);
assert.match(appointmentEmailReminders, /CREATE TABLE appointment_reminder_checkpoint\b/);
assert.match(
  communityInteractionNotifications,
  /ADD COLUMN group_community_interaction_enabled boolean NOT NULL DEFAULT true/,
);
for (const kind of ['COMMUNITY_COMMENT', 'COMMUNITY_REPLY', 'COMMUNITY_REACTION']) {
  assert.match(communityInteractionNotifications, new RegExp(`'${kind}'`));
}
assert.match(communityInteractionNotifications, /OPEN_COMMUNITY_POST/);
assert.match(safetyDirectoryAreaAliases, /area-alias-ha-noi-canonical/);
assert.match(safetyDirectoryAreaAliases, /area-alias-da-nang-canonical/);
assert.match(safetyDirectoryAreaAliases, /area-alias-hcm-canonical/);
assert.match(safetyDirectoryAreaAliases, /ON CONFLICT \(seed_key\) DO NOTHING/);
assert.match(safetyDirectoryAreaAliases, /differs from reviewed release/);
assert.doesNotMatch(safetyDirectoryAreaAliases, /CREATE DATABASE|CREATE SCHEMA/i);
assert.match(reviewedResourceCatalogue, /^-- Up Migration/m);
assert.match(reviewedResourceCatalogue, /Story: MB-556/);
assert.match(reviewedResourceCatalogue, /catalogue_visibility = 'DIRECT_ONLY'/);
assert.doesNotMatch(reviewedResourceCatalogue, /SET category\s*=/);
assert.doesNotMatch(reviewedResourceCatalogue, /source_organization\s*=\s*'MentalBridge'/);
assert.match(reviewedResourceCatalogue, /INSERT INTO resource\b/);
assert.match(reviewedResourceCatalogue, /INSERT INTO resource_eligibility_publication\b/);
assert.match(reviewedResourceCatalogue, /INSERT INTO resource_eligibility_declaration\b/);
assert.match(reviewedResourceCatalogue, /https:\/\/www\.youtube\.com\/watch\?v=wfDTp2GogaQ/);
assert.match(reviewedResourceCatalogue, /https:\/\/www\.youtube\.com\/watch\?v=tfkhkFwCtxs/);
assert.match(reviewedResourceCatalogue, /https:\/\/www\.youtube\.com\/watch\?v=9GURt2pvdAg/);
assert.match(reviewedResourceCatalogue, /<> 15/);
assert.match(reviewedResourceCatalogue, /<> 27/);
assert.match(
  reviewedResourceCatalogue,
  /SupportGuide replacements must preserve moderate PRIMARY coverage/,
);
assert.doesNotMatch(reviewedResourceCatalogue, /CREATE DATABASE|CREATE SCHEMA/i);
const areaAliasValues = safetyDirectoryAreaAliases.match(
  /INSERT INTO safety_directory_area_alias[\s\S]*?\bVALUES\s*([\s\S]*?)\s*ON CONFLICT \(seed_key\)/,
)?.[1];
assert.ok(areaAliasValues, 'Controlled area alias seed must contain an INSERT value list');
const areaAliases = [...areaAliasValues.matchAll(/\('[0-9a-f-]{36}',\s*'((?:''|[^'])*)',/gi)].map(
  ([, alias]) => alias.replaceAll("''", "'"),
);
const normalisedAreaAliases = areaAliases.map((alias) => alias.trim().toLowerCase());
assert.equal(
  new Set(normalisedAreaAliases).size,
  normalisedAreaAliases.length,
  'Controlled area aliases must be unique after lower(btrim(alias_text))',
);
assert.equal(controlledDemoFixture.policyVersion, 'content-eligibility-v1');
assert.equal(controlledDemoFixture.locale, 'vi-VN');
assert.equal(controlledDemoFixture.reviewEvidence.storyKey, 'MB-337');
assert.deepEqual(controlledDemoFixture.reviewEvidence.subtaskKeys, [
  'MB-350',
  'MB-351',
  'MB-352',
  'MB-353',
]);
assert.match(controlledDemoFixture.reviewEvidence.reviewerId, /^[0-9a-f-]{36}$/);
assert.equal(
  controlledDemoFixture.reviewEvidence.dataBoundary,
  'SYNTHETIC_CONTROLLED_DEMO_NO_PRODUCTION_PERSONAL_DATA',
);
assert.equal(controlledDemoFixture.reviewEvidence.items.length, 6);
assert.equal(
  new Set(controlledDemoFixture.reviewEvidence.items.map(({ resourceId }) => resourceId)).size,
  6,
);
for (const item of controlledDemoFixture.reviewEvidence.items) {
  assert.equal(item.contentVersion, '0');
  assert.equal(item.locale, 'vi-VN');
  assert.equal(item.publicationState, 'PUBLISHED');
  assert.ok(item.sourceProvenance.length > 0);
  assert.deepEqual(item.decisions.map(({ targetDomain }) => targetDomain).sort(), [
    'ANXIETY_SYMPTOMS',
    'DEPRESSIVE_SYMPTOMS',
  ]);
  for (const decision of item.decisions) {
    assert.ok(decision.rationale.length > 0);
    if (decision.decision === 'ELIGIBLE') {
      assert.ok(['PRIMARY', 'ADJUNCT'].includes(decision.role));
      assert.ok(decision.screeningLevels.length > 0);
      assert.ok(decision.supportTiers.length > 0);
    } else {
      assert.equal(decision.decision, 'INELIGIBLE');
      assert.equal(decision.role, null);
      assert.deepEqual(decision.screeningLevels, []);
      assert.deepEqual(decision.supportTiers, []);
    }
  }
}
assert.equal(controlledDemoFixture.request.requests.length, 10);
assert.equal(controlledDemoFixture.expectedResults.length, 10);
assert.deepEqual(
  controlledDemoFixture.expectedResults.map(({ outcome }) => outcome),
  [
    'ELIGIBLE',
    'ELIGIBLE',
    'ELIGIBLE',
    'ELIGIBLE',
    'INELIGIBLE',
    'INELIGIBLE',
    'STALE',
    'INELIGIBLE',
    'INELIGIBLE',
    'INELIGIBLE',
  ],
);
assert.deepEqual(
  controlledDemoFixture.expectedResults.slice(-2).map(({ reasonCode }) => reasonCode),
  ['DOMAIN_OR_PATHWAY_NOT_ELIGIBLE', 'DOMAIN_OR_PATHWAY_NOT_ELIGIBLE'],
);
console.log(
  'Validated every Content/Notification owner migration and the controlled eligibility matrix',
);
