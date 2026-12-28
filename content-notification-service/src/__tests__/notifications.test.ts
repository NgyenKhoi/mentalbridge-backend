import { describe, expect, it, vi } from 'vitest';

import type { DatabaseService } from '../database/database.service.js';
import {
  decodeNotificationCursor,
  notificationAction,
  NotificationRepository,
} from '../notifications/notification.repository.js';
import { NotificationService } from '../notifications/notification.service.js';

const ownerId = 'a13e4567-e89b-42d3-a456-426614174000';
const resourceId = 'b13e4567-e89b-42d3-a456-426614174000';

function service() {
  const repository = { create: vi.fn() } as unknown as NotificationRepository;
  return { repository, subject: new NotificationService(repository) };
}

function command() {
  return {
    ownerId,
    kind: 'SYSTEM_RESOURCE',
    title: 'Tài nguyên mới',
    body: 'Một tài nguyên đã được cập nhật.',
    occurredAt: new Date().toISOString(),
    action: { type: 'OPEN_RESOURCE', targetId: resourceId },
    source: 'CONTENT',
    sourceIdentity: `resource:${resourceId}:0`,
    priority: 'NORMAL',
  };
}

const cursorOf = (createdAt: unknown, id: unknown = resourceId): string =>
  Buffer.from(JSON.stringify([createdAt, id]), 'utf8').toString('base64url');

describe('notification inbox cursor', () => {
  it('keeps the microseconds of the last row so rows sharing its millisecond stay reachable', async () => {
    const row = (id: string) => ({
      id,
      category: 'ACHIEVEMENT_EARNED',
      title: 'Bạn vừa đạt một thành tựu mới',
      body: 'Thành tựu',
      action_type: null,
      action_target_id: null,
      priority: 'NORMAL',
      read_at: null,
      occurred_at: new Date('2026-12-28T10:00:00.123Z'),
      created_at: new Date('2026-12-28T10:00:00.123Z'),
      created_at_cursor: '2026-12-28T10:00:00.123456Z',
      expires_at: new Date('2027-01-28T10:00:00.000Z'),
      source: 'ACHIEVEMENT_V1',
      source_identity: id,
    });
    const query = vi.fn(async (text: string) => ({
      rows: text.includes('count(*)')
        ? [{ count: '2' }]
        : text.includes('ORDER BY')
          ? [row(resourceId), row(ownerId)]
          : [],
    }));
    const repository = new NotificationRepository({
      withTransaction: (operation: (client: { query: typeof query }) => unknown) =>
        operation({ query }),
    } as unknown as DatabaseService);

    const page = await repository.list(ownerId, 1, null);

    expect(decodeNotificationCursor(page.nextCursor!)).toEqual({
      createdAt: '2026-12-28T10:00:00.123456Z',
      id: resourceId,
    });
  });

  it('still decodes a millisecond cursor issued before the change', () => {
    expect(decodeNotificationCursor(cursorOf('2026-12-28T10:00:00.123Z'))).toEqual({
      createdAt: '2026-12-28T10:00:00.123Z',
      id: resourceId,
    });
  });

  it.each([
    '2026-02-30T10:00:00.123456Z',
    '2026-12-28T10:00:00.1234Z',
    "2026-12-28T10:00:00.123Z'",
    'infinity',
    1,
  ])('rejects the malformed cursor instant %s', (createdAt) => {
    expect(decodeNotificationCursor(cursorOf(createdAt))).toBeNull();
  });
});

describe('NotificationService producer boundary', () => {
  it('accepts only approved action types and passes a stable fingerprint to persistence', async () => {
    const { repository, subject } = service();
    vi.mocked(repository.create).mockResolvedValue({ id: 'saved' } as never);
    const payload = command();

    await subject.create(payload);
    await subject.create(payload);

    expect(repository.create).toHaveBeenCalledTimes(2);
    expect(vi.mocked(repository.create).mock.calls[0][1]).toMatch(/^[0-9a-f]{64}$/);
    expect(vi.mocked(repository.create).mock.calls[1][1]).toBe(
      vi.mocked(repository.create).mock.calls[0][1],
    );
  });

  it('accepts the closed appointment deep-link action', async () => {
    const { repository, subject } = service();
    vi.mocked(repository.create).mockResolvedValue({ id: 'saved' } as never);

    await subject.create({
      ...command(),
      kind: 'APPOINTMENT',
      action: { type: 'OPEN_APPOINTMENT', targetId: resourceId },
    });

    expect(repository.create).toHaveBeenCalledOnce();
  });

  it('accepts the targetless SupportPlan daily reminder and derives its fixed route', async () => {
    const { repository, subject } = service();
    vi.mocked(repository.create).mockResolvedValue({ id: 'saved' } as never);

    await subject.create({
      ...command(),
      kind: 'SUPPORT_PLAN_DAILY_REMINDER',
      action: { type: 'OPEN_SUPPORT_PLAN' },
      source: 'CARE_SUPPORT_PLAN',
      sourceIdentity: 'SUPPORT_PLAN_DAILY_REMINDER:2026-11-15',
    });

    expect(repository.create).toHaveBeenCalledOnce();
    expect(notificationAction('OPEN_SUPPORT_PLAN', null)).toEqual({
      type: 'OPEN_SUPPORT_PLAN',
      targetId: null,
      href: '/support-plan',
    });
  });

  it('deep-links an achievement notice to its flower without putting the id in targetId', () => {
    expect(notificationAction('OPEN_ACHIEVEMENTS', null, 'resource.first-completion')).toEqual({
      type: 'OPEN_ACHIEVEMENTS',
      targetId: null,
      href: '/achievements?highlight=resource.first-completion',
    });
    expect(notificationAction('OPEN_ACHIEVEMENTS', null)).toEqual({
      type: 'OPEN_ACHIEVEMENTS',
      targetId: null,
      href: '/achievements',
    });
    expect(notificationAction('OPEN_SUPPORT_PLAN', null, 'resource.first-completion').href).toBe(
      '/support-plan',
    );
  });

  it.each([
    { ...command(), action: { type: 'OPEN_SUPPORT_PLAN', targetId: resourceId } },
    { ...command(), externalUrl: 'https://untrusted.example' },
    { ...command(), action: { type: 'OPEN_RESOURCE' } },
    { ...command(), action: { type: 'OPEN_MESSAGES', targetId: resourceId } },
    { ...command(), action: { type: 'OPEN_EXTERNAL', targetId: resourceId } },
    { ...command(), journalText: 'raw journal content' },
  ])('rejects malformed actions and unexpected sensitive producer fields', async (payload) => {
    const { repository, subject } = service();
    await expect(subject.create(payload)).rejects.toMatchObject({ status: 422 });
    expect(repository.create).not.toHaveBeenCalled();
  });
});
