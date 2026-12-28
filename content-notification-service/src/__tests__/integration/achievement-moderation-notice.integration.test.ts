import { createHash, randomUUID } from 'node:crypto';
import { readFile, readdir } from 'node:fs/promises';
import { exportSPKI, generateKeyPair } from 'jose';
import { GenericContainer, type StartedTestContainer } from 'testcontainers';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';

import { AchievementRepository } from '../../achievements/achievement.repository.js';
import { CommunityNotificationRepository } from '../../community-notifications/community-notification.repository.js';
import { loadConfiguration } from '../../configuration/configuration.js';
import { DatabaseService } from '../../database/database.service.js';
import { toNotificationItem } from '../../notifications/notification.repository.js';
import type { NotificationRow } from '../../notifications/notification.types.js';
import { PushDeviceRepository } from '../../push-delivery/push-device.repository.js';
import { SpecialistNotificationLiveRepository } from '../../specialist-notifications/specialist-notification-live.repository.js';

describe('achievement and moderation notices on owned PostgreSQL', () => {
  let postgres: StartedTestContainer;
  let db: DatabaseService;
  let achievements: AchievementRepository;
  let community: CommunityNotificationRepository;
  let live: SpecialistNotificationLiveRepository;

  beforeAll(async () => {
    postgres = await new GenericContainer('postgres:16-alpine')
      .withEnvironment({
        POSTGRES_USER: 'synthetic',
        POSTGRES_PASSWORD: 'synthetic',
        POSTGRES_DB: 'fixui1219',
      })
      .withExposedPorts(5432)
      .start();
    const keys = await generateKeyPair('RS256');
    db = new DatabaseService(
      loadConfiguration({
        NODE_ENV: 'test',
        LOG_LEVEL: 'silent',
        DATABASE_URL: `postgres://synthetic:synthetic@${postgres.getHost()}:${String(
          postgres.getMappedPort(5432),
        )}/fixui1219`,
        IDENTITY_JWT_ISSUER: 'synthetic-identity',
        IDENTITY_JWT_AUDIENCE: 'synthetic-api',
        IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(keys.publicKey),
      }),
    );
    await vi.waitFor(() => db.check(), { timeout: 30_000 });
    const migrations = (await readdir(new URL('../../../migrations/', import.meta.url)))
      .filter((name) => /^\d+_.+\.sql$/.test(name))
      .sort((a, b) => parseInt(a) - parseInt(b));
    for (const name of migrations)
      await db.query(
        await readFile(new URL('../../../migrations/' + name, import.meta.url), 'utf8'),
      );
    achievements = new AchievementRepository(db);
    community = new CommunityNotificationRepository(db);
    live = new SpecialistNotificationLiveRepository(db);
  });

  afterAll(async () => {
    await db?.onModuleDestroy();
    await postgres?.stop();
  });

  async function notices(owner: string) {
    return (
      await db.query<{ category: string; body: string; action_type: string; live: string }>(
        `SELECT n.category, n.body, n.action_type, count(o.id)::text AS live
         FROM notification n LEFT JOIN specialist_notification_live_outbox o ON o.notification_id = n.id
         WHERE n.recipient_id = $1 GROUP BY n.id ORDER BY n.created_at, n.id`,
        [owner],
      )
    ).rows;
  }

  it('baselines earned achievements silently, then notifies each new one exactly once', async () => {
    const owner = randomUUID();
    const first = { definitionId: 'journal.first-entry', title: 'Trang viết đầu tiên' };
    const streak = { definitionId: 'journal.streak-3-days', title: 'Một nhịp viết ba ngày' };
    const resource = { definitionId: 'resource.first-completion', title: 'Lần hoàn thành đầu' };
    await db.query('INSERT INTO notification_preference (user_id) VALUES ($1)', [owner]);

    await expect(achievements.recordEarned(owner, [first], true, randomUUID())).resolves.toBe(0);
    await expect(
      Promise.all([
        achievements.recordEarned(owner, [first, streak], true, randomUUID()),
        achievements.recordEarned(owner, [first, streak], true, randomUUID()),
      ]),
    ).resolves.toEqual(expect.arrayContaining([0, 1]));
    await expect(
      achievements.recordEarned(owner, [first, streak], true, randomUUID()),
    ).resolves.toBe(0);
    await expect(
      achievements.recordEarned(owner, [first, streak, resource], false, randomUUID()),
    ).resolves.toBe(0);
    await expect(
      achievements.recordEarned(owner, [first, streak, resource], true, randomUUID()),
    ).resolves.toBe(0);

    expect(await notices(owner)).toEqual([
      {
        category: 'ACHIEVEMENT_EARNED',
        body: 'Một nhịp viết ba ngày',
        action_type: 'OPEN_ACHIEVEMENTS',
        live: '1',
      },
    ]);
    const notificationId = (
      await db.query<{ notification_id: string }>(
        `SELECT notification_id FROM achievement_notice
         WHERE owner_id = $1 AND definition_id = 'journal.streak-3-days'`,
        [owner],
      )
    ).rows[0]?.notification_id;
    await expect(live.eligible(notificationId ?? '', owner, 'USER')).resolves.toBe(notificationId);
    const row = (
      await db.query<NotificationRow>('SELECT * FROM notification WHERE id = $1', [notificationId])
    ).rows[0];
    expect(row && toNotificationItem(row).action).toEqual({
      type: 'OPEN_ACHIEVEMENTS',
      targetId: null,
      href: '/achievements?highlight=journal.streak-3-days',
    });
    expect(
      (await achievements.read(owner)).preference,
      'baselining must not change the visibility version',
    ).toEqual({ visibilityState: 'VISIBLE', version: '0' });
  });

  it('records a brand-new owner baseline even with nothing earned, so the first achievement notifies', async () => {
    const owner = randomUUID();
    await expect(achievements.recordEarned(owner, [], true, randomUUID())).resolves.toBe(0);
    await expect(
      achievements.recordEarned(
        owner,
        [{ definitionId: 'emotion.first-check-in', title: 'Lần ghi nhận đầu tiên' }],
        true,
        randomUUID(),
      ),
    ).resolves.toBe(1);
  });

  it('never notifies a hidden achievement collection', async () => {
    const owner = randomUUID();
    await achievements.recordEarned(owner, [], true, randomUUID());
    await achievements.setVisibility(owner, 'HIDDEN', '0');
    await expect(
      achievements.recordEarned(
        owner,
        [{ definitionId: 'journal.first-entry', title: 'Trang viết đầu tiên' }],
        true,
        randomUUID(),
      ),
    ).resolves.toBe(0);
    expect(await notices(owner)).toEqual([]);
  });

  it('delivers a post-removed notice with the guidelines action and a live pointer', async () => {
    const owner = randomUUID();
    const eventId = randomUUID();
    const result = await community.materialize(
      {
        eventId,
        ownerId: owner,
        kind: 'COMMUNITY_POST_REMOVED',
        title: 'Bài viết của bạn đã bị gỡ',
        body: 'Bài viết của bạn đã được gỡ khỏi Cộng đồng.',
        occurredAt: new Date().toISOString(),
        actionType: 'OPEN_COMMUNITY_GUIDELINES',
      },
      'a'.repeat(64),
    );

    expect(result).toMatchObject({ delivered: true, replayed: false });
    const row = (
      await db.query<{ action_target_id: string | null; source_identity: string }>(
        'SELECT action_target_id, source_identity FROM notification WHERE id = $1',
        [result.notificationId],
      )
    ).rows[0];
    expect(row).toEqual({ action_target_id: null, source_identity: eventId });
    expect(await notices(owner)).toMatchObject([
      { category: 'COMMUNITY_POST_REMOVED', action_type: 'OPEN_COMMUNITY_GUIDELINES', live: '1' },
    ]);
    await expect(live.eligible(result.notificationId ?? '', owner, 'USER')).resolves.toBe(
      result.notificationId,
    );
    await db.query(
      'UPDATE notification_preference SET group_community_interaction_enabled = false WHERE user_id = $1',
      [owner],
    );
    await expect(live.eligible(result.notificationId ?? '', owner, 'USER')).resolves.toBeNull();
  });

  it('settles a pending push when the owner turns its content group off afterwards', async () => {
    const owner = randomUUID();
    const push = new PushDeviceRepository(db);
    await db.query(
      'INSERT INTO notification_preference (user_id, channel_push_enabled) VALUES ($1, true)',
      [owner],
    );
    await push.register(
      owner,
      {
        installationId: randomUUID(),
        platform: 'ANDROID',
        provider: 'EXPO',
        providerToken: 'not-persisted-by-repository',
        permissionStatus: 'GRANTED',
      },
      { ciphertext: 'token', iv: 'iv', authTag: 'tag', hash: '7'.repeat(64) },
    );
    await achievements.recordEarned(owner, [], true, randomUUID());
    await achievements.recordEarned(
      owner,
      [{ definitionId: 'journal.first-entry', title: 'Trang viết đầu tiên' }],
      true,
      randomUUID(),
    );
    await community.materialize(
      {
        eventId: randomUUID(),
        ownerId: owner,
        kind: 'COMMUNITY_POST_REMOVED',
        title: 'Bài viết của bạn đã bị gỡ',
        body: 'Bài viết của bạn đã được gỡ khỏi Cộng đồng.',
        occurredAt: new Date().toISOString(),
        actionType: 'OPEN_COMMUNITY_GUIDELINES',
      },
      '7'.repeat(64),
    );
    const attempts = async () =>
      (
        await db.query<{ category: string; state: string; failure_code: string | null }>(
          `SELECT n.category, a.state, a.failure_code
           FROM push_delivery_attempt a JOIN notification n ON n.id = a.notification_id
           WHERE n.recipient_id = $1 ORDER BY n.category`,
          [owner],
        )
      ).rows;
    await push.materializeCandidates(100);
    expect(await attempts()).toEqual([
      { category: 'ACHIEVEMENT_EARNED', state: 'PENDING', failure_code: null },
      { category: 'COMMUNITY_POST_REMOVED', state: 'PENDING', failure_code: null },
    ]);

    await db.query(
      `UPDATE notification_preference
       SET group_community_interaction_enabled = false, group_streak_milestone_enabled = false
       WHERE user_id = $1`,
      [owner],
    );
    expect((await push.claim(100)).filter((claim) => claim.ownerId === owner)).toEqual([]);
    await push.settleIneligible();

    expect(await attempts()).toEqual([
      {
        category: 'ACHIEVEMENT_EARNED',
        state: 'SUPPRESSED',
        failure_code: 'CONTENT_GROUP_DISABLED',
      },
      {
        category: 'COMMUNITY_POST_REMOVED',
        state: 'SUPPRESSED',
        failure_code: 'CONTENT_GROUP_DISABLED',
      },
    ]);
  });

  it('pushes a live pointer for report and invitation notices but not for chat messages', async () => {
    const owner = randomUUID();
    const materialize = (kind: 'COMMUNITY_REPORT' | 'COMMUNITY_INVITATION' | 'COMMUNITY_MESSAGE') =>
      community.materialize(
        {
          eventId: randomUUID(),
          ownerId: owner,
          kind,
          title: 'Thông báo cộng đồng',
          body: 'Nội dung cố định.',
          occurredAt: new Date().toISOString(),
          ...(kind === 'COMMUNITY_REPORT'
            ? { actionType: 'OPEN_COMMUNITY_GUIDELINES' as const }
            : {
                actionType: 'OPEN_COMMUNITY_CONVERSATION' as const,
                actionTargetId: randomUUID(),
              }),
        },
        createHash('sha256').update(kind).digest('hex'),
      );
    const report = await materialize('COMMUNITY_REPORT');
    const invitation = await materialize('COMMUNITY_INVITATION');
    const message = await materialize('COMMUNITY_MESSAGE');

    for (const result of [report, invitation, message])
      expect(result).toMatchObject({ delivered: true, replayed: false });
    await expect(live.eligible(report.notificationId ?? '', owner, 'USER')).resolves.toBe(
      report.notificationId,
    );
    await expect(live.eligible(invitation.notificationId ?? '', owner, 'USER')).resolves.toBe(
      invitation.notificationId,
    );
    await expect(live.eligible(message.notificationId ?? '', owner, 'USER')).resolves.toBeNull();
  });
});
