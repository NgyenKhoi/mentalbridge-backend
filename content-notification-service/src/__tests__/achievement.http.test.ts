import type { INestApplication } from '@nestjs/common';
import { exportSPKI, generateKeyPair, SignJWT, type KeyLike } from 'jose';
import request from 'supertest';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { createApplication } from '../application.js';
import { AchievementPreferenceVersionMismatchError } from '../achievements/achievement.repository.js';
import type { AchievementRepository } from '../achievements/achievement.repository.js';
import type { AchievementVisibility } from '../achievements/achievement.types.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import type { NotificationPreferenceRepository } from '../notification-preferences/notification-preference.repository.js';
import type { NotificationPreferences } from '../notification-preferences/notification-preference.types.js';
import type { ReminderActivityClient } from '../reminders/reminder-activity.client.js';

const ISSUER = 'https://identity.local.mentalbridge';
const AUDIENCE = 'mentalbridge-api';
const OWNER_A = 'a13e4567-e89b-42d3-a456-426614174000';
const OWNER_B = 'b13e4567-e89b-42d3-a456-426614174000';
let privateKey: KeyLike;
let publicKey: string;
let app: INestApplication;
let repository: AchievementRepository;
let activityClient: ReminderActivityClient;
let visibility: Map<string, { value: AchievementVisibility; version: number }>;
let ownerPreferences: NotificationPreferences;

function notificationPreferences(): NotificationPreferences {
  return {
    notificationsEnabled: true,
    channels: { inApp: true, email: false, push: false },
    contentGroups: {
      journalReminder: true,
      emotionCheckIn: true,
      streakMilestone: true,
      screeningReassessment: true,
      appointmentMessage: true,
      resourceSystem: true,
      communityInteraction: true,
      supportPlanReminder: true,
    },
    dailyReminderTime: '20:00',
    quietHours: { enabled: false, start: '22:00', end: '07:00', timeZone: 'UTC' },
    email: {
      cadence: 'IMMEDIATE',
      wellbeingDigestEnabled: false,
      resourceRemindersEnabled: false,
      dailyDigestTime: '19:00',
      resourceReminderTime: '18:30',
      appointmentRemindersEnabled: false,
    },
    version: 0,
    updatedAt: '2026-10-13T00:00:00.000Z',
  };
}

beforeAll(async () => {
  const keys = await generateKeyPair('RS256');
  privateKey = keys.privateKey;
  publicKey = await exportSPKI(keys.publicKey);
});

beforeEach(async () => {
  visibility = new Map();
  ownerPreferences = notificationPreferences();
  repository = {
    read: vi.fn(async (ownerId: string) => ({
      facts:
        ownerId === OWNER_A
          ? [
              {
                kind: 'RESOURCE_COMPLETION' as const,
                resourceId: '123e4567-e89b-42d3-a456-426614174000',
                contentVersion: '4',
                localDate: '2026-10-12',
                occurredAt: '2026-10-12T05:00:00.000Z',
              },
            ]
          : [],
      preference: {
        visibilityState: visibility.get(ownerId)?.value ?? 'VISIBLE',
        version: String(visibility.get(ownerId)?.version ?? 0),
      },
    })),
    recordEarned: vi.fn(async () => 2),
    setVisibility: vi.fn(
      async (ownerId: string, value: AchievementVisibility, expectedVersion: string) => {
        const current = visibility.get(ownerId) ?? { value: 'VISIBLE' as const, version: 0 };
        if (String(current.version) !== expectedVersion) {
          throw new AchievementPreferenceVersionMismatchError();
        }
        visibility.set(ownerId, { value, version: current.version + 1 });
      },
    ),
  } as unknown as AchievementRepository;
  activityClient = {
    get: vi.fn(async (ownerAccountId: string, timezone: string) => ({
      asOfLocalDate: '2026-10-13',
      timezone,
      journal: { completedToday: false, currentStreak: 0, longestStreak: 3 },
      emotionCheckIn: { completedToday: false, currentStreak: 0, longestStreak: 1 },
      achievementFacts: {
        ownerAccountId,
        journal: {
          distinctDays: 3,
          longestStreak: 3,
          firstOccurredAt: '2026-10-01T01:00:00.000Z',
          streakMilestones: [
            { days: 3, reachedAt: '2026-10-03T01:00:00.000Z' },
            { days: 7, reachedAt: null },
          ],
        },
        emotionCheckIn: {
          distinctDays: 1,
          longestStreak: 1,
          firstOccurredAt: '2026-10-02T01:00:00.000Z',
          streakMilestones: [
            { days: 3, reachedAt: null },
            { days: 7, reachedAt: null },
          ],
        },
        companion: { firstMessageAt: '2026-10-04T01:00:00.000Z' },
      },
      interpretation: 'FACTUAL_ACTIVITY_NOT_ADHERENCE_OR_RECOVERY' as const,
    })),
  };
  const configuration = {
    NODE_ENV: 'test',
    PORT: 3003,
    DATABASE_URL: 'postgres://test:test@localhost:5432/test',
    DB_POOL_MAX: 2,
    DB_IDLE_TIMEOUT_MS: 100,
    DB_CONNECT_TIMEOUT_MS: 100,
    LOG_LEVEL: 'silent',
    CORS_ORIGINS: '',
    SERVICE_NAME: 'content-notification-service',
    ALLOWED_ORIGINS: [],
    IDENTITY_JWT_ISSUER: ISSUER,
    IDENTITY_JWT_AUDIENCE: AUDIENCE,
    IDENTITY_JWT_PUBLIC_KEY: publicKey,
    IDENTITY_JWT_CLOCK_TOLERANCE_SECONDS: 0,
    JOURNAL_AI_SERVICE_URL: 'http://localhost:3005',
    JOURNAL_AI_SERVICE_TIMEOUT_MS: 2_000,
    JOURNAL_AI_REMINDER_SERVICE_TOKEN: undefined,
    REMINDER_SCHEDULER_ENABLED: false,
    REMINDER_SCHEDULER_INTERVAL_MS: 60_000,
    REMINDER_SCHEDULER_BATCH_SIZE: 100,
  } as ServiceConfiguration;
  app = await createApplication(configuration, {
    readinessProbe: { check: async () => undefined },
    achievementRepository: repository,
    reminderActivityClient: activityClient,
    notificationPreferenceRepository: {
      getOrCreate: vi.fn(async () => structuredClone(ownerPreferences)),
    } as unknown as NotificationPreferenceRepository,
    reminderClock: { now: () => new Date('2026-10-13T05:00:00.000Z') },
  });
  await app.init();
});

afterEach(async () => app.close());

async function token(subject = OWNER_A, roles = ['USER']): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  return new SignJWT({ roles })
    .setProtectedHeader({ alg: 'RS256' })
    .setSubject(subject)
    .setIssuer(ISSUER)
    .setAudience(AUDIENCE)
    .setIssuedAt(now)
    .setExpirationTime(now + 300)
    .sign(privateKey);
}

describe('achievement HTTP boundary', () => {
  it('keeps legacy catalogs compatible and exposes distinct-day milestones only by explicit opt-in', async () => {
    const legacy = await request(app.getHttpServer())
      .get('/api/v1/achievements?timezone=UTC')
      .set('Authorization', `Bearer ${await token(OWNER_A)}`)
      .expect(200);
    expect(legacy.body.items).toHaveLength(11);
    expect(legacy.body.sources).toHaveLength(4);
    expect(legacy.body.items.some((item: { domain: string }) => item.domain === 'COMPANION')).toBe(
      false,
    );
    expect(
      legacy.body.sources.some((source: { domain: string }) => source.domain === 'COMPANION'),
    ).toBe(false);
    expect(
      legacy.body.items.some(
        (item: { progress: { unit: string } | null }) => item.progress?.unit === 'DISTINCT_DAY',
      ),
    ).toBe(false);
  });
  it('serializes every item with exactly the public achievement contract fields', async () => {
    const response = await request(app.getHttpServer())
      .get('/api/v1/achievements?garden=true&timezone=UTC')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200);

    const itemKeys = [
      'definitionId',
      'description',
      'domain',
      'evidenceClass',
      'kind',
      'privacy',
      'progress',
      'ruleVersion',
      'status',
      'tier',
      'title',
      'unlockedAt',
    ];
    const progressKeys = ['current', 'target', 'unit'];

    expect(response.body.items).toHaveLength(21);
    for (const item of response.body.items) {
      expect(Object.keys(item).sort()).toEqual(itemKeys);
      if (item.progress !== null) {
        expect(Object.keys(item.progress).sort()).toEqual(progressKeys);
      }
    }
  });

  it('requires authentication and keeps facts owner-bound', async () => {
    await request(app.getHttpServer()).get('/api/v1/achievements?timezone=UTC').expect(401);
    const owner = await request(app.getHttpServer())
      .get('/api/v1/achievements?garden=true&timezone=Asia%2FHo_Chi_Minh')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200)
      .expect('ETag', '"0"')
      .expect('Cache-Control', 'private, no-store');
    expect(owner.body.items).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ definitionId: 'journal.first-entry', status: 'EARNED' }),
        expect.objectContaining({ definitionId: 'resource.first-completion', status: 'EARNED' }),
        expect.objectContaining({
          definitionId: 'companion.first-message',
          status: 'EARNED',
          unlockedAt: '2026-10-04T01:00:00.000Z',
        }),
        expect.objectContaining({ definitionId: 'journey.new-chapter', status: 'DEFERRED' }),
      ]),
    );
    expect(owner.body.sources).toContainEqual({
      domain: 'COMPANION',
      availability: 'AVAILABLE',
      asOfLocalDate: null,
    });
    await request(app.getHttpServer())
      .get('/api/v1/achievements?timezone=UTC')
      .set('Authorization', `Bearer ${await token(OWNER_B)}`)
      .expect(200);
    expect(repository.read).toHaveBeenCalledWith(OWNER_B);
    expect(activityClient.get).toHaveBeenCalledWith(
      OWNER_B,
      'UTC',
      expect.any(String),
      false,
      false,
    );
  });

  it('fails a wrong-owner activity response closed without hiding resource truth', async () => {
    const foreign = await activityClient.get(OWNER_B, 'UTC', 'fixture');
    vi.mocked(activityClient.get).mockResolvedValueOnce(foreign);
    const response = await request(app.getHttpServer())
      .get('/api/v1/achievements?timezone=UTC')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200);
    expect(response.body.sources).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ domain: 'JOURNAL', availability: 'UNAVAILABLE' }),
        expect.objectContaining({ domain: 'RESOURCE', availability: 'AVAILABLE' }),
      ]),
    );
    expect(response.body.items).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          definitionId: 'journal.first-entry',
          status: 'SOURCE_UNAVAILABLE',
        }),
        expect.objectContaining({ definitionId: 'resource.first-completion', status: 'EARNED' }),
      ]),
    );
  });

  it('reports the companion source unavailable when an older Journal/AI omits the fact', async () => {
    const current = await activityClient.get(OWNER_A, 'UTC', 'fixture');
    vi.mocked(activityClient.get).mockResolvedValueOnce({
      ...current,
      achievementFacts: { ...current.achievementFacts, companion: undefined },
    });
    const response = await request(app.getHttpServer())
      .get('/api/v1/achievements?garden=true&timezone=UTC')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200);
    expect(response.body.sources).toEqual(
      expect.arrayContaining([
        { domain: 'COMPANION', availability: 'UNAVAILABLE', asOfLocalDate: null },
        expect.objectContaining({ domain: 'JOURNAL', availability: 'AVAILABLE' }),
      ]),
    );
    expect(response.body.items).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          definitionId: 'companion.first-message',
          status: 'SOURCE_UNAVAILABLE',
          unlockedAt: null,
          progress: null,
        }),
        expect.objectContaining({ definitionId: 'journal.first-entry', status: 'EARNED' }),
      ]),
    );
  });

  it('fails a wrong-timezone activity response closed', async () => {
    const mismatched = await activityClient.get(OWNER_A, 'UTC', 'fixture');
    vi.mocked(activityClient.get).mockResolvedValueOnce({
      ...mismatched,
      timezone: 'Asia/Ho_Chi_Minh',
    });
    const response = await request(app.getHttpServer())
      .get('/api/v1/achievements?timezone=UTC')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200);
    expect(response.body.items).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          definitionId: 'emotion.first-check-in',
          status: 'SOURCE_UNAVAILABLE',
        }),
      ]),
    );
  });

  it('updates privacy with optimistic concurrency and preserves achievement facts', async () => {
    const authorization = `Bearer ${await token()}`;
    const changed = await request(app.getHttpServer())
      .put('/api/v1/achievements/preference?timezone=UTC')
      .set('Authorization', authorization)
      .set('If-Match', '"0"')
      .send({ visibilityState: 'HIDDEN' })
      .expect(200)
      .expect('ETag', '"1"');
    expect(changed.body).toMatchObject({ visibilityState: 'HIDDEN', preferenceVersion: '1' });
    expect(changed.body.items).toHaveLength(11);
    expect(changed.body.sources).toHaveLength(4);
    expect(changed.body.items).toEqual(
      expect.arrayContaining([expect.objectContaining({ status: 'EARNED' })]),
    );
    await request(app.getHttpServer())
      .put('/api/v1/achievements/preference?timezone=UTC')
      .set('Authorization', authorization)
      .set('If-Match', '"0"')
      .send({ visibilityState: 'VISIBLE' })
      .expect(412);
  });

  it('validates timezone, preference shape, and version preconditions', async () => {
    const authorization = `Bearer ${await token()}`;
    await request(app.getHttpServer())
      .get('/api/v1/achievements?timezone=Not_A_Timezone')
      .set('Authorization', authorization)
      .expect(422);
    await request(app.getHttpServer())
      .put('/api/v1/achievements/preference?timezone=UTC')
      .set('Authorization', authorization)
      .send({ visibilityState: 'HIDDEN' })
      .expect(428);
    await request(app.getHttpServer())
      .put('/api/v1/achievements/preference?timezone=UTC')
      .set('Authorization', authorization)
      .set('If-Match', '"0"')
      .send({ visibilityState: 'HIDDEN', clinicalScore: 8 })
      .expect(422);
  });

  it('evaluates the caller now and returns the delivered notice count', async () => {
    const response = await request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', `Bearer ${await token()}`)
      .set('x-correlation-id', 'c13e4567-e89b-42d3-a456-426614174000')
      .expect(200)
      .expect('Cache-Control', 'private, no-store');
    expect(response.body).toEqual({ notified: 2 });
    expect(activityClient.get).toHaveBeenCalledWith(
      OWNER_A,
      'UTC',
      'c13e4567-e89b-42d3-a456-426614174000',
      true,
      true,
    );
    expect(repository.recordEarned).toHaveBeenCalledWith(
      OWNER_A,
      expect.arrayContaining([expect.objectContaining({ definitionId: 'journal.first-entry' })]),
      true,
      'c13e4567-e89b-42d3-a456-426614174000',
    );
  });

  it('evaluates nothing while the owner blocks in-app notifications', async () => {
    ownerPreferences = { ...notificationPreferences(), notificationsEnabled: false };
    const response = await request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(200);
    expect(response.body).toEqual({ notified: 0 });
    expect(activityClient.get).not.toHaveBeenCalled();
    expect(repository.recordEarned).not.toHaveBeenCalled();
  });

  it('skips a second evaluation while one for the same owner is running', async () => {
    let release: (value: number) => void = () => undefined;
    vi.mocked(repository.recordEarned).mockImplementationOnce(
      () => new Promise<number>((resolve) => (release = resolve)),
    );
    const authorization = `Bearer ${await token()}`;
    const first = request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', authorization)
      .then((response) => response);
    await vi.waitFor(() => expect(repository.recordEarned).toHaveBeenCalledOnce());
    const second = await request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', authorization)
      .expect(200);
    expect(second.body).toEqual({ notified: 0 });
    release(1);
    expect((await first).body).toEqual({ notified: 1 });
  });

  it('requires an authenticated USER and maps an activity outage to 503', async () => {
    await request(app.getHttpServer()).post('/api/v1/achievements/evaluations').expect(401);
    await request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', `Bearer ${await token(OWNER_A, ['SPECIALIST'])}`)
      .expect(403);
    vi.mocked(activityClient.get).mockRejectedValueOnce(new Error('down'));
    await request(app.getHttpServer())
      .post('/api/v1/achievements/evaluations')
      .set('Authorization', `Bearer ${await token()}`)
      .expect(503);
  });
});
