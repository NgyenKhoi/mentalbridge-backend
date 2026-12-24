-- Up Migration
-- Migration: 34_expire_past_daily_reminders
-- Service: content-notification-service
-- Story: owner bug round 4 - daily reminders lapse after their day

-- Daily reminders created before the reminder-time fix kept the 90-day inbox retention, so past
-- "hôm nay" reminders stayed unread forever. New ones expire at the next local day start; give the
-- old ones one day, which leaves today's reminder until tomorrow and drops every older one.
UPDATE notification
SET expires_at = GREATEST(occurred_at, created_at) + interval '1 day'
WHERE category IN ('JOURNAL_REMINDER', 'EMOTION_CHECKIN_REMINDER', 'SUPPORT_PLAN_DAILY_REMINDER')
  AND expires_at > GREATEST(occurred_at, created_at) + interval '1 day';
