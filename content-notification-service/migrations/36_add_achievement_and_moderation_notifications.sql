-- Up Migration
-- Migration: 36_add_achievement_and_moderation_notifications
-- Service: content-notification-service
-- Story: fixui-1219 - Achievement earned and Community post removed notifications

ALTER TABLE notification DROP CONSTRAINT ck_notification_kind;
ALTER TABLE notification ADD CONSTRAINT ck_notification_kind CHECK (category IN (
  'REMINDER', 'MESSAGE', 'APPOINTMENT', 'SYSTEM_RESOURCE',
  'ASSESSMENT_REASSESSMENT', 'STREAK_MILESTONE', 'JOURNAL_REMINDER',
  'EMOTION_CHECKIN_REMINDER', 'JOURNAL_STREAK_MILESTONE', 'EMOTION_STREAK_MILESTONE',
  'COMMUNITY_COMMENT', 'COMMUNITY_REPLY', 'COMMUNITY_REACTION',
  'COMMUNITY_MESSAGE', 'COMMUNITY_REQUEST', 'COMMUNITY_INVITATION',
  'COMMUNITY_POST_REMOVED', 'ACHIEVEMENT_EARNED',
  'ASSESSMENT_RESULT_AVAILABLE', 'SUPPORT_GUIDE_AVAILABLE', 'ACCOUNT_STATUS',
  'SUPPORT_PLAN_DAILY_REMINDER',
  'ASSESSMENT', 'CHAT', 'FOLLOW_UP', 'SAFETY', 'SYSTEM'
));

ALTER TABLE notification DROP CONSTRAINT ck_notification_action;
ALTER TABLE notification ADD CONSTRAINT ck_notification_action CHECK (
  (action_type IS NULL AND action_target_id IS NULL)
  OR (action_type IN ('OPEN_JOURNAL', 'OPEN_MESSAGES', 'OPEN_APPOINTMENTS', 'OPEN_RESOURCES',
    'OPEN_ASSESSMENTS', 'OPEN_SPECIALIST_APPOINTMENTS', 'OPEN_SUPPORT_PLAN',
    'OPEN_ACHIEVEMENTS', 'OPEN_COMMUNITY_GUIDELINES')
    AND action_target_id IS NULL)
  OR (action_type IN ('OPEN_RESOURCE', 'OPEN_COMMUNITY_POST', 'OPEN_SUPPORT_GUIDE',
    'OPEN_COMMUNITY_CONVERSATION', 'OPEN_COMMUNITY_REQUEST', 'OPEN_COMMUNITY_INVITATION',
    'OPEN_APPOINTMENT') AND action_target_id IS NOT NULL)
);

ALTER TABLE achievement_preference ADD COLUMN notices_baselined_at timestamptz;

CREATE TABLE achievement_notice (
  owner_id uuid NOT NULL,
  definition_id varchar(64) NOT NULL CHECK (definition_id ~ '^[a-z]+(\.[a-z0-9-]+)+$'),
  notification_id uuid REFERENCES notification(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (owner_id, definition_id)
);
