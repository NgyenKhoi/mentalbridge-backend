import { Inject, Injectable } from '@nestjs/common';

import { DATABASE_SERVICE_TOKEN } from '../application.tokens.js';
import type { DatabaseService } from '../database/database.service.js';
import type {
  NotificationActionType,
  NotificationCreate,
  NotificationCursor,
  NotificationItem,
  NotificationOperationsSummary,
  NotificationPage,
  NotificationRow,
} from './notification.types.js';

const COLUMNS = `id, recipient_id, category, title, body, action_type, action_target_id,
  priority, read_at, expires_at, occurred_at, created_at, source, source_identity,
  request_fingerprint, delivery_state, deleted_at, version`;

const LEGACY_KIND: Readonly<Record<string, NotificationItem['kind']>> = {
  ASSESSMENT: 'ASSESSMENT_REASSESSMENT',
  CHAT: 'MESSAGE',
  FOLLOW_UP: 'REMINDER',
  SAFETY: 'SYSTEM_RESOURCE',
  SYSTEM: 'SYSTEM_RESOURCE',
};

export class NotificationDedupeConflictError extends Error {
  constructor() {
    super('Notification source identity was reused with different content');
    this.name = 'NotificationDedupeConflictError';
  }
}

export type NotificationMutationResult =
  | Readonly<{ outcome: 'UPDATED'; item: NotificationItem }>
  | Readonly<{ outcome: 'GONE' }>
  | Readonly<{ outcome: 'NOT_FOUND' }>;

function iso(value: Date | string): string {
  return new Date(value).toISOString();
}

export function notificationAction(
  type: NotificationActionType | null,
  targetId: string | null,
  // Achievement definition ids are not UUIDs, so they ride only in the href, never in targetId.
  achievementId: string | null = null,
): NotificationItem['action'] {
  if (!type) return null;
  const href: Readonly<Record<string, string>> = {
    OPEN_JOURNAL: '/journal',
    OPEN_MESSAGES: '/messages',
    OPEN_APPOINTMENTS: '/appointments',
    OPEN_RESOURCES: '/resources',
    OPEN_ASSESSMENTS: '/assessments',
    OPEN_SPECIALIST_APPOINTMENTS: '/specialist/appointments',
    OPEN_SUPPORT_PLAN: '/support-plan',
    OPEN_ACHIEVEMENTS: '/achievements',
    OPEN_COMMUNITY_GUIDELINES: '/terms',
  };
  return {
    type,
    targetId,
    href:
      type === 'OPEN_RESOURCE' && targetId
        ? `/resources/${encodeURIComponent(targetId)}`
        : type === 'OPEN_APPOINTMENT' && targetId
          ? `/appointments/${encodeURIComponent(targetId)}`
          : type === 'OPEN_SUPPORT_GUIDE' && targetId
            ? `/support-guides/${encodeURIComponent(targetId)}`
            : type === 'OPEN_COMMUNITY_POST' && targetId
              ? `/community/${encodeURIComponent(targetId)}`
              : type === 'OPEN_COMMUNITY_CONVERSATION' && targetId
                ? `/community/chat/conversations/${encodeURIComponent(targetId)}`
                : type === 'OPEN_COMMUNITY_REQUEST' && targetId
                  ? `/community/chat/requests/${encodeURIComponent(targetId)}`
                  : type === 'OPEN_COMMUNITY_INVITATION' && targetId
                    ? `/community/chat/invitations/${encodeURIComponent(targetId)}`
                    : type === 'OPEN_ACHIEVEMENTS' && achievementId
                      ? `/achievements?highlight=${encodeURIComponent(achievementId)}`
                      : href[type],
  };
}

export function toNotificationItem(row: NotificationRow): NotificationItem {
  return {
    id: row.id,
    kind: LEGACY_KIND[row.category] ?? (row.category as NotificationItem['kind']),
    title: row.title,
    body: row.body,
    priority: row.priority,
    occurredAt: iso(row.occurred_at),
    createdAt: iso(row.created_at),
    read: row.read_at !== null,
    readAt: row.read_at === null ? null : iso(row.read_at),
    action: notificationAction(
      row.action_type,
      row.action_target_id,
      row.source === 'ACHIEVEMENT_V1' ? row.source_identity : null,
    ),
    lifecycleState: 'ACTIVE',
    expiresAt: iso(row.expires_at),
  };
}

@Injectable()
export class NotificationRepository {
  constructor(
    @Inject(DATABASE_SERVICE_TOKEN)
    private readonly db: DatabaseService,
  ) {}

  async create(command: NotificationCreate, fingerprint: string): Promise<NotificationItem> {
    const inserted = await this.db.query<NotificationRow>(
      `INSERT INTO notification
         (recipient_id, category, title, body, action_type, action_target_id, priority,
          expires_at, occurred_at, source, source_identity, request_fingerprint)
       VALUES ($1,$2,$3,$4,$5,$6,$7,
         COALESCE($8::timestamptz, now() + interval '90 days'),$9,$10,$11,$12)
       ON CONFLICT (recipient_id, source, source_identity) DO NOTHING
       RETURNING ${COLUMNS}`,
      [
        command.ownerId,
        command.kind,
        command.title,
        command.body,
        command.action?.type ?? null,
        command.action?.targetId ?? null,
        command.priority,
        command.expiresAt ?? null,
        command.occurredAt,
        command.source,
        command.sourceIdentity,
        fingerprint,
      ],
    );
    if (inserted.rows[0]) return toNotificationItem(inserted.rows[0]);

    const existing = await this.db.query<NotificationRow>(
      `SELECT ${COLUMNS}
       FROM notification
       WHERE recipient_id = $1 AND source = $2 AND source_identity = $3`,
      [command.ownerId, command.source, command.sourceIdentity],
    );
    if (!existing.rows[0] || existing.rows[0].request_fingerprint !== fingerprint) {
      throw new NotificationDedupeConflictError();
    }
    return toNotificationItem(existing.rows[0]);
  }

  async list(
    ownerId: string,
    limit: number,
    cursor: NotificationCursor | null,
  ): Promise<NotificationPage> {
    return this.db.withTransaction(async (client) => {
      await client.query(
        `UPDATE notification
         SET deleted_at = now(), version = version + 1
         WHERE recipient_id = $1 AND deleted_at IS NULL AND expires_at <= now()`,
        [ownerId],
      );
      const count = await client.query<{ count: string }>(
        `SELECT count(*)::text AS count
         FROM notification
         WHERE recipient_id = $1 AND delivery_state = 'DELIVERED'
           AND deleted_at IS NULL AND expires_at > now() AND read_at IS NULL`,
        [ownerId],
      );
      const page = await client.query<NotificationRow & { created_at_cursor: string }>(
        `SELECT ${COLUMNS},
           to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
             AS created_at_cursor
         FROM notification
         WHERE recipient_id = $1 AND delivery_state = 'DELIVERED'
           AND deleted_at IS NULL AND expires_at > now()
           AND ($2::timestamptz IS NULL OR (created_at, id) < ($2::timestamptz, $3::uuid))
         ORDER BY created_at DESC, id DESC
         LIMIT $4`,
        [ownerId, cursor?.createdAt ?? null, cursor?.id ?? null, limit + 1],
      );
      const hasMore = page.rows.length > limit;
      const visibleRows = page.rows.slice(0, limit);
      const last = hasMore ? visibleRows.at(-1) : undefined;
      return {
        items: visibleRows.map(toNotificationItem),
        nextCursor: last ? encodeNotificationCursor(last.created_at_cursor, last.id) : null,
        hasMore,
        unreadCount: Number(count.rows[0]?.count ?? 0),
      };
    });
  }

  async markRead(ownerId: string, notificationId: string): Promise<NotificationMutationResult> {
    const updated = await this.db.query<NotificationRow>(
      `UPDATE notification
       SET read_at = COALESCE(read_at, now()),
           version = version + CASE WHEN read_at IS NULL THEN 1 ELSE 0 END
       WHERE id = $1 AND recipient_id = $2 AND deleted_at IS NULL
         AND expires_at > now() AND delivery_state = 'DELIVERED'
       RETURNING ${COLUMNS}`,
      [notificationId, ownerId],
    );
    if (updated.rows[0]) return { outcome: 'UPDATED', item: toNotificationItem(updated.rows[0]) };
    return {
      outcome: (await this.ownerRecordExists(ownerId, notificationId)) ? 'GONE' : 'NOT_FOUND',
    };
  }

  async markAllRead(ownerId: string): Promise<number> {
    const result = await this.db.query(
      `UPDATE notification
       SET read_at = now(), version = version + 1
       WHERE recipient_id = $1 AND read_at IS NULL AND deleted_at IS NULL
         AND expires_at > now() AND delivery_state = 'DELIVERED'`,
      [ownerId],
    );
    return result.rowCount ?? 0;
  }

  async delete(ownerId: string, notificationId: string): Promise<'DELETED' | 'NOT_FOUND'> {
    return this.db.withTransaction(async (client) => {
      const result = await client.query(
        `UPDATE notification
         SET deleted_at = COALESCE(deleted_at, now()),
             version = version + CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END
         WHERE id = $1 AND recipient_id = $2`,
        [notificationId, ownerId],
      );
      if ((result.rowCount ?? 0) === 0) return 'NOT_FOUND';
      await client.query(
        `UPDATE push_delivery_attempt
         SET state = 'SUPPRESSED', failure_code = 'NOTIFICATION_DELETED', updated_at = now()
         WHERE notification_id = $1 AND state IN ('PENDING', 'FAILED', 'PROCESSING')`,
        [notificationId],
      );
      return 'DELETED';
    });
  }

  private async ownerRecordExists(ownerId: string, notificationId: string): Promise<boolean> {
    const result = await this.db.query(
      `SELECT 1 FROM notification WHERE id = $1 AND recipient_id = $2`,
      [notificationId, ownerId],
    );
    return Boolean(result.rows[0]);
  }

  async getOperationsSummary(): Promise<NotificationOperationsSummary> {
    const asOf = new Date().toISOString();
    const inAppResult = await this.db.query<{
      total: string;
      delivered: string;
      pending: string;
      failed: string;
      cancelled: string;
      unread: string;
      read: string;
    }>(
      `SELECT
        COUNT(*)::text AS total,
        COUNT(*) FILTER (WHERE delivery_state = 'DELIVERED')::text AS delivered,
        COUNT(*) FILTER (WHERE delivery_state = 'PENDING')::text AS pending,
        COUNT(*) FILTER (WHERE delivery_state = 'FAILED')::text AS failed,
        COUNT(*) FILTER (WHERE delivery_state = 'CANCELLED')::text AS cancelled,
        COUNT(*) FILTER (WHERE delivery_state = 'DELIVERED' AND read_at IS NULL AND deleted_at IS NULL AND expires_at > now())::text AS unread,
        COUNT(*) FILTER (WHERE delivery_state = 'DELIVERED' AND read_at IS NOT NULL)::text AS read
       FROM notification`,
    );

    const emailResult = await this.db.query<{
      total: string;
      pending: string;
      processing: string;
      delivered: string;
      failed: string;
      suppressed: string;
      invalidated: string;
    }>(
      `SELECT
        COUNT(*)::text AS total,
        COUNT(*) FILTER (WHERE delivery_state = 'PENDING')::text AS pending,
        COUNT(*) FILTER (WHERE delivery_state = 'PROCESSING')::text AS processing,
        COUNT(*) FILTER (WHERE delivery_state = 'DELIVERED')::text AS delivered,
        COUNT(*) FILTER (WHERE delivery_state = 'FAILED')::text AS failed,
        COUNT(*) FILTER (WHERE delivery_state = 'SUPPRESSED')::text AS suppressed,
        COUNT(*) FILTER (WHERE delivery_state = 'INVALIDATED')::text AS invalidated
       FROM appointment_email_reminder`,
    );

    const inAppRow = inAppResult.rows[0];
    const emailRow = emailResult.rows[0];

    return {
      source: 'CONTENT_NOTIFICATION',
      asOf,
      inApp: {
        total: Number(inAppRow.total),
        delivered: Number(inAppRow.delivered),
        pending: Number(inAppRow.pending),
        failed: Number(inAppRow.failed),
        cancelled: Number(inAppRow.cancelled),
        unread: Number(inAppRow.unread),
        read: Number(inAppRow.read),
      },
      emailReminders: {
        total: Number(emailRow.total),
        pending: Number(emailRow.pending),
        processing: Number(emailRow.processing),
        delivered: Number(emailRow.delivered),
        failed: Number(emailRow.failed),
        suppressed: Number(emailRow.suppressed),
        invalidated: Number(emailRow.invalidated),
      },
    };
  }
}

export function encodeNotificationCursor(createdAt: string, id: string): string {
  return Buffer.from(JSON.stringify([createdAt, id]), 'utf8').toString('base64url');
}

export function decodeNotificationCursor(value: string): NotificationCursor | null {
  try {
    if (!/^[A-Za-z0-9_-]{1,256}$/.test(value)) return null;
    const parsed: unknown = JSON.parse(Buffer.from(value, 'base64url').toString('utf8'));
    if (!Array.isArray(parsed) || parsed.length !== 2) return null;
    const createdAt: unknown = parsed[0];
    const id: unknown = parsed[1];
    if (
      typeof createdAt !== 'string' ||
      !/\.\d{3}(?:\d{3})?Z$/.test(createdAt) ||
      new Date(createdAt).toISOString().slice(0, 23) !== createdAt.slice(0, 23) ||
      typeof id !== 'string' ||
      !/^[\da-f]{8}-[\da-f]{4}-[1-5][\da-f]{3}-[89ab][\da-f]{3}-[\da-f]{12}$/i.test(id)
    ) {
      return null;
    }
    return { createdAt, id };
  } catch {
    return null;
  }
}
