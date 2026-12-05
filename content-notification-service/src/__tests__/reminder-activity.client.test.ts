import { ServiceUnavailableException } from '@nestjs/common';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { ServiceConfiguration } from '../configuration/configuration.js';
import { JournalAiReminderActivityClient } from '../reminders/reminder-activity.client.js';

const configuration = {
  JOURNAL_AI_SERVICE_URL: 'http://journal-ai.test:3000',
  JOURNAL_AI_SERVICE_TIMEOUT_MS: 500,
  JOURNAL_AI_REMINDER_SERVICE_TOKEN: 'test-reminder-service-token-at-least-32-characters',
} as ServiceConfiguration;

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('JournalAiReminderActivityClient', () => {
  it('uses the scoped service credential and validates the minimized projection', async () => {
    const fetch = vi.fn().mockResolvedValue(
      Response.json({
        asOfLocalDate: '2026-09-24',
        timezone: 'Asia/Ho_Chi_Minh',
        journal: { completedToday: true, currentStreak: 2, longestStreak: 4 },
        emotionCheckIn: { completedToday: false, currentStreak: 1, longestStreak: 5 },
        achievementFacts: {
          ownerAccountId: 'a13e4567-e89b-42d3-a456-426614174000',
          journal: {
            distinctDays: 4,
            longestStreak: 4,
            firstOccurredAt: '2026-09-20T01:00:00.000Z',
            streakMilestones: [
              { days: 3, reachedAt: '2026-09-22T01:00:00.000Z' },
              { days: 7, reachedAt: null },
            ],
          },
          emotionCheckIn: {
            distinctDays: 5,
            longestStreak: 5,
            firstOccurredAt: '2026-09-18T01:00:00.000Z',
            streakMilestones: [
              { days: 3, reachedAt: '2026-09-20T01:00:00.000Z' },
              { days: 7, reachedAt: null },
            ],
          },
        },
        interpretation: 'FACTUAL_ACTIVITY_NOT_ADHERENCE_OR_RECOVERY',
      }),
    );
    vi.stubGlobal('fetch', fetch);

    const result = await new JournalAiReminderActivityClient(configuration).get(
      'a13e4567-e89b-42d3-a456-426614174000',
      'Asia/Ho_Chi_Minh',
      'f872f72d-d5f1-48ce-a889-b7d1015347d6',
    );

    expect(result.journal.completedToday).toBe(true);
    const [url, request] = fetch.mock.calls[0] as [URL, RequestInit];
    expect(url.toString()).toBe('http://journal-ai.test:3000/internal/v1/notification-activity');
    expect(request.method).toBe('POST');
    expect(new Headers(request.headers).get('x-mentalbridge-service-token')).toBe(
      configuration.JOURNAL_AI_REMINDER_SERVICE_TOKEN,
    );
    expect(new Headers(request.headers).get('x-correlation-id')).toBe(
      'f872f72d-d5f1-48ce-a889-b7d1015347d6',
    );
    expect(JSON.parse(String(request.body))).toEqual({
      ownerAccountId: 'a13e4567-e89b-42d3-a456-426614174000',
      timezone: 'Asia/Ho_Chi_Minh',
    });
  });

  it('requests the companion fact only on demand and tolerates its absence', async () => {
    const facts = {
      distinctDays: 0,
      longestStreak: 0,
      firstOccurredAt: null,
      streakMilestones: [
        { days: 3, reachedAt: null },
        { days: 7, reachedAt: null },
      ],
    };
    const body = (companion?: object) => ({
      asOfLocalDate: '2026-09-24',
      timezone: 'UTC',
      journal: { completedToday: false, currentStreak: 0, longestStreak: 0 },
      emotionCheckIn: { completedToday: false, currentStreak: 0, longestStreak: 0 },
      achievementFacts: {
        ownerAccountId: 'a13e4567-e89b-42d3-a456-426614174000',
        journal: facts,
        emotionCheckIn: facts,
        ...(companion ? { companion } : {}),
      },
      interpretation: 'FACTUAL_ACTIVITY_NOT_ADHERENCE_OR_RECOVERY',
    });
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(Response.json(body({ firstMessageAt: '2026-09-23T03:00:00.000Z' })))
      .mockResolvedValueOnce(Response.json(body()))
      .mockResolvedValueOnce(
        Response.json(body({ firstMessageAt: null, message: 'private chat text' })),
      );
    vi.stubGlobal('fetch', fetch);
    const client = new JournalAiReminderActivityClient(configuration);
    const get = () =>
      client.get('a13e4567-e89b-42d3-a456-426614174000', 'UTC', 'correlation', true);

    expect((await get()).achievementFacts.companion).toEqual({
      firstMessageAt: '2026-09-23T03:00:00.000Z',
    });
    expect((fetch.mock.calls[0] as [URL])[0].toString()).toBe(
      'http://journal-ai.test:3000/internal/v1/notification-activity?include=companion',
    );
    expect((await get()).achievementFacts.companion).toBeUndefined();
    await expect(get()).rejects.toBeInstanceOf(ServiceUnavailableException);
  });

  it('maps dependency failures and malformed projections to unavailable', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ journalText: 'private' })));

    await expect(
      new JournalAiReminderActivityClient(configuration).get(
        'a13e4567-e89b-42d3-a456-426614174000',
        'UTC',
        'correlation',
      ),
    ).rejects.toBeInstanceOf(ServiceUnavailableException);
  });

  it('opts into minimal garden facts and accepts older providers without treating absent evidence as zero', async () => {
    const fact = {
      distinctDays: 0,
      longestStreak: 0,
      firstOccurredAt: null,
      streakMilestones: [
        { days: 3, reachedAt: null },
        { days: 7, reachedAt: null },
      ],
    };
    const distinct = [3, 7, 14].map((days) => ({ days, reachedAt: null }));
    const body = (garden: boolean) => ({
      asOfLocalDate: '2026-09-24',
      timezone: 'UTC',
      journal: { completedToday: false, currentStreak: 0, longestStreak: 0 },
      emotionCheckIn: { completedToday: false, currentStreak: 0, longestStreak: 0 },
      achievementFacts: {
        ownerAccountId: 'a13e4567-e89b-42d3-a456-426614174000',
        journal: { ...fact, ...(garden ? { distinctDayMilestones: distinct } : {}) },
        emotionCheckIn: fact,
        companion: { firstMessageAt: null },
      },
      interpretation: 'FACTUAL_ACTIVITY_NOT_ADHERENCE_OR_RECOVERY',
    });
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(Response.json(body(true)))
      .mockResolvedValueOnce(Response.json(body(false)))
      .mockResolvedValueOnce(
        Response.json({
          ...body(true),
          achievementFacts: {
            ...body(true).achievementFacts,
            journal: {
              ...fact,
              distinctDayMilestones: [
                { days: 3, reachedAt: '2026-09-24T00:00:00Z' },
                ...distinct.slice(1),
              ],
            },
          },
        }),
      );
    vi.stubGlobal('fetch', fetch);
    const client = new JournalAiReminderActivityClient(configuration);
    const get = () =>
      client.get('a13e4567-e89b-42d3-a456-426614174000', 'UTC', 'correlation', true, true);
    expect((await get()).achievementFacts.journal.distinctDayMilestones).toEqual(distinct);
    expect((fetch.mock.calls[0] as [URL])[0].searchParams.get('garden')).toBe('true');
    expect((await get()).achievementFacts.journal.distinctDayMilestones).toBeUndefined();
    await expect(get()).rejects.toBeInstanceOf(ServiceUnavailableException);
  });
});
