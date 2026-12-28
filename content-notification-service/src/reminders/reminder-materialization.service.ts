import { createHash } from 'node:crypto';
import { Inject, Injectable } from '@nestjs/common';

import type { AchievementService } from '../achievements/achievement.service.js';
import {
  ACHIEVEMENT_SERVICE_TOKEN,
  NOTIFICATION_SERVICE_TOKEN,
  REMINDER_ACTIVITY_CLIENT_TOKEN,
  REMINDER_CLOCK_TOKEN,
} from '../application.tokens.js';
import type { NotificationPreferences } from '../notification-preferences/notification-preference.types.js';
import { NotificationDedupeConflictError } from '../notifications/notification.repository.js';
import type { NotificationService } from '../notifications/notification.service.js';
import type { NotificationCreate, NotificationKind } from '../notifications/notification.types.js';
import { SUPPORT_PLAN_REMINDER_COPY } from '../push-delivery/push-copy.js';
import type { NotificationActivity, ReminderActivityClient } from './reminder-activity.client.js';
import { SupportPlanReminderClient } from './support-plan-reminder.client.js';

const MILESTONES = new Set([7, 14, 30]);

export interface ReminderClock {
  now(): Date;
}

export const localParts = (instant: Date, timezone: string): { date: string; minutes: number } => {
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone: timezone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(instant);
  const value = (type: Intl.DateTimeFormatPartTypes): string =>
    parts.find((candidate) => candidate.type === type)?.value ?? '';
  return {
    date: `${value('year')}-${value('month')}-${value('day')}`,
    minutes: Number(value('hour')) * 60 + Number(value('minute')),
  };
};

export const reminderVariant = (ownerId: string, localDate: string): 0 | 1 =>
  (createHash('sha256').update(`${ownerId}:${localDate}`).digest()[0] & 1) as 0 | 1;

const JOURNAL_TITLES = [
  'Bạn chưa viết nhật ký hôm nay',
  'Đừng quên viết vài dòng nhật ký hôm nay nhé',
] as const;
const EMOTION_TITLES = [
  'Bạn chưa ghi nhận cảm xúc hôm nay',
  'Đừng quên ghi nhận cảm xúc hôm nay nhé',
] as const;

const timeMinutes = (value: string): number => {
  const [hour, minute] = value.split(':').map(Number);
  return hour * 60 + minute;
};

export const localDayStart = (localDate: string, timezone: string, minutes = 0): string => {
  const [year, month, day] = localDate.split('-').map(Number);
  const target = Date.UTC(year, month - 1, day, 0, minutes);
  const formatter = new Intl.DateTimeFormat('en-US', {
    timeZone: timezone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
  });
  let instant = target;
  for (let attempt = 0; attempt < 3; attempt += 1) {
    const parts = formatter.formatToParts(new Date(instant));
    const value = (type: Intl.DateTimeFormatPartTypes): number =>
      Number(parts.find((candidate) => candidate.type === type)?.value ?? '0');
    const representedAsUtc = Date.UTC(
      value('year'),
      value('month') - 1,
      value('day'),
      value('hour'),
      value('minute'),
      value('second'),
    );
    const adjustment = target - representedAsUtc;
    instant += adjustment;
    if (adjustment === 0) break;
  }
  return new Date(instant).toISOString();
};

export const isQuietHour = (
  preferences: Pick<NotificationPreferences, 'quietHours'>,
  instant: Date,
): boolean => {
  if (!preferences.quietHours.enabled) return false;
  const current = localParts(instant, preferences.quietHours.timeZone).minutes;
  const start = timeMinutes(preferences.quietHours.start);
  const end = timeMinutes(preferences.quietHours.end);
  return start < end ? current >= start && current < end : current >= start || current < end;
};

/** The local date after `localDate` (YYYY-MM-DD), calendar arithmetic only. */
export const nextLocalDate = (localDate: string): string => {
  const [year, month, day] = localDate.split('-').map(Number);
  return new Date(Date.UTC(year, month - 1, day + 1)).toISOString().slice(0, 10);
};

/** A daily reminder is due at the owner's reminder time and means nothing after its local day. */
type ReminderTiming = Readonly<{ occurredAt: string; expiresAt: string }>;

const reminderTiming = (
  now: Date,
  localDate: string,
  timeZone: string,
  dailyReminderTime: string,
): ReminderTiming | null => {
  const dueAt = localDayStart(localDate, timeZone, timeMinutes(dailyReminderTime));
  if (now < new Date(dueAt)) return null;
  return { occurredAt: dueAt, expiresAt: localDayStart(nextLocalDate(localDate), timeZone) };
};

const command = (
  ownerId: string,
  kind: NotificationKind,
  localDate: string,
  occurredAt: string,
  title: string,
  body: string,
  action?: NotificationCreate['action'],
  expiresAt?: string,
): NotificationCreate => ({
  ownerId,
  kind,
  title,
  body,
  occurredAt,
  ...(expiresAt ? { expiresAt } : {}),
  ...(action ? { action } : {}),
  source: 'JOURNAL_AI_ACTIVITY',
  sourceIdentity: `${kind}:${localDate}`,
  priority: 'NORMAL',
});

@Injectable()
export class ReminderMaterializationService {
  // shortcut: per-process memory, a restart costs one extra Care call per owner (inbox insert is idempotent); persist if scheduler goes multi-instance at scale
  private readonly planChecked = new Map<string, string>();

  constructor(
    @Inject(REMINDER_ACTIVITY_CLIENT_TOKEN)
    private readonly activityClient: ReminderActivityClient,
    @Inject(NOTIFICATION_SERVICE_TOKEN)
    private readonly notifications: NotificationService,
    @Inject(REMINDER_CLOCK_TOKEN) private readonly clock: ReminderClock,
    @Inject(SupportPlanReminderClient) private readonly supportPlan: SupportPlanReminderClient,
    @Inject(ACHIEVEMENT_SERVICE_TOKEN)
    private readonly achievements: Pick<AchievementService, 'notifyEarned'>,
  ) {}

  async materializeSupportPlan(
    ownerId: string,
    preferences: NotificationPreferences,
    correlationId: string,
  ): Promise<number> {
    const now = this.clock.now();
    if (
      !this.supportPlan.isConfigured() ||
      !preferences.notificationsEnabled ||
      !preferences.channels.inApp ||
      !preferences.contentGroups.supportPlanReminder ||
      isQuietHour(preferences, now)
    ) {
      return 0;
    }
    const timeZone = preferences.quietHours.timeZone;
    const localDate = localParts(now, timeZone).date;
    if (this.planChecked.get(ownerId) === localDate) return 0;
    const timing = reminderTiming(now, localDate, timeZone, preferences.dailyReminderTime);
    if (!timing) return 0;

    if (!(await this.supportPlan.eligible(ownerId, now, correlationId))) {
      this.planChecked.set(ownerId, localDate);
      return 0;
    }
    await this.createForLocalDay({
      ownerId,
      kind: 'SUPPORT_PLAN_DAILY_REMINDER',
      ...SUPPORT_PLAN_REMINDER_COPY,
      ...timing,
      action: { type: 'OPEN_SUPPORT_PLAN' },
      source: 'CARE_SUPPORT_PLAN',
      sourceIdentity: `SUPPORT_PLAN_DAILY_REMINDER:${localDate}`,
      priority: 'NORMAL',
    });
    this.planChecked.set(ownerId, localDate);
    return 1;
  }

  async materialize(
    ownerId: string,
    preferences: NotificationPreferences,
    correlationId: string,
  ): Promise<number> {
    const now = this.clock.now();
    if (
      !preferences.notificationsEnabled ||
      !preferences.channels.inApp ||
      isQuietHour(preferences, now) ||
      (!preferences.contentGroups.journalReminder &&
        !preferences.contentGroups.emotionCheckIn &&
        !preferences.contentGroups.streakMilestone)
    ) {
      return 0;
    }

    const activity = await this.currentActivity(ownerId, preferences, now, correlationId);
    if (!activity) return 0;

    const occurredAt = localDayStart(activity.asOfLocalDate, activity.timezone);
    // Journal and emotion reminders wait for the owner's reminder time, like the support-plan one.
    const timing = reminderTiming(
      now,
      activity.asOfLocalDate,
      activity.timezone,
      preferences.dailyReminderTime,
    );
    const commands = this.commands(ownerId, activity, occurredAt, preferences, timing);
    for (const notification of commands) {
      await this.createForLocalDay(notification);
    }
    const achievements = await this.notifyAchievements(
      ownerId,
      activity,
      preferences,
      correlationId,
    );
    return commands.length + achievements;
  }

  /** On-demand evaluation for POST /api/v1/achievements/evaluations, with materialize's gates. */
  async materializeAchievements(
    ownerId: string,
    preferences: NotificationPreferences,
    correlationId: string,
  ): Promise<number> {
    const now = this.clock.now();
    if (
      !preferences.notificationsEnabled ||
      !preferences.channels.inApp ||
      isQuietHour(preferences, now)
    ) {
      return 0;
    }
    const activity = await this.currentActivity(ownerId, preferences, now, correlationId);
    if (!activity) return 0;
    return this.notifyAchievements(ownerId, activity, preferences, correlationId);
  }

  private async createForLocalDay(notification: NotificationCreate): Promise<void> {
    try {
      await this.notifications.create(notification);
    } catch (error) {
      // The identity is one owner, kind and local day; an edited reminder time or zone only redates it.
      if (!(error instanceof NotificationDedupeConflictError)) throw error;
    }
  }

  private async currentActivity(
    ownerId: string,
    preferences: NotificationPreferences,
    now: Date,
    correlationId: string,
  ): Promise<NotificationActivity | null> {
    const activity = await this.activityClient.get(
      ownerId,
      preferences.quietHours.timeZone,
      correlationId,
      true,
      true,
    );
    const local = localParts(now, preferences.quietHours.timeZone);
    return activity.timezone === preferences.quietHours.timeZone &&
      activity.asOfLocalDate === local.date
      ? activity
      : null;
  }

  private notifyAchievements(
    ownerId: string,
    activity: NotificationActivity,
    preferences: NotificationPreferences,
    correlationId: string,
  ): Promise<number> {
    return this.achievements.notifyEarned(
      ownerId,
      activity.achievementFacts,
      preferences.contentGroups.streakMilestone,
      correlationId,
    );
  }

  private commands(
    ownerId: string,
    activity: NotificationActivity,
    occurredAt: string,
    preferences: NotificationPreferences,
    timing: ReminderTiming | null,
  ): NotificationCreate[] {
    const commands: NotificationCreate[] = [];
    const variant = reminderVariant(ownerId, activity.asOfLocalDate);
    if (timing && preferences.contentGroups.journalReminder && !activity.journal.completedToday) {
      commands.push(
        command(
          ownerId,
          'JOURNAL_REMINDER',
          activity.asOfLocalDate,
          timing.occurredAt,
          JOURNAL_TITLES[variant],
          'Nhật ký hôm nay vẫn đang mở nếu bạn muốn ghi lại điều mình đang nghĩ.',
          { type: 'OPEN_JOURNAL' },
          timing.expiresAt,
        ),
      );
    }
    if (
      timing &&
      preferences.contentGroups.emotionCheckIn &&
      !activity.emotionCheckIn.completedToday
    ) {
      commands.push(
        command(
          ownerId,
          'EMOTION_CHECKIN_REMINDER',
          activity.asOfLocalDate,
          timing.occurredAt,
          EMOTION_TITLES[variant],
          'Một lần ghi nhận ngắn giúp bạn lưu lại cảm nhận của chính mình trong ngày.',
          undefined,
          timing.expiresAt,
        ),
      );
    }
    if (preferences.contentGroups.streakMilestone) {
      if (activity.journal.completedToday && MILESTONES.has(activity.journal.currentStreak)) {
        commands.push(
          command(
            ownerId,
            'JOURNAL_STREAK_MILESTONE',
            activity.asOfLocalDate,
            occurredAt,
            `Bạn đã viết nhật ký ${String(activity.journal.currentStreak)} ngày liên tiếp`,
            'Đây là số ngày có nhật ký liên tiếp theo múi giờ hiện tại của bạn.',
            { type: 'OPEN_JOURNAL' },
          ),
        );
      }
      if (
        activity.emotionCheckIn.completedToday &&
        MILESTONES.has(activity.emotionCheckIn.currentStreak)
      ) {
        commands.push(
          command(
            ownerId,
            'EMOTION_STREAK_MILESTONE',
            activity.asOfLocalDate,
            occurredAt,
            `Bạn đã ghi nhận cảm xúc ${String(activity.emotionCheckIn.currentStreak)} ngày liên tiếp`,
            'Đây là số ngày có ghi nhận cảm xúc liên tiếp, không phải đánh giá sức khỏe hay tiến triển.',
          ),
        );
      }
    }
    return commands;
  }
}
