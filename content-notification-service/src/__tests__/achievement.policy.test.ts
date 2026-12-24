import { describe, expect, it } from 'vitest';

import { calculateAchievements } from '../achievements/achievement.policy.js';
import type { AchievementResourceFact } from '../achievements/achievement.types.js';

const activity = {
  journal: {
    distinctDays: 7,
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
} as const;

function resource(
  kind: AchievementResourceFact['kind'],
  resourceId: string,
  localDate: string,
): AchievementResourceFact {
  return {
    kind,
    resourceId,
    contentVersion: '1',
    localDate,
    occurredAt: `${localDate}T02:00:00.000Z`,
  };
}

describe('achievement policy v1', () => {
  it('adds distinct-day rewards without changing streak rules or inventing source timestamps', () => {
    const days = [3, 7, 14].map((value) => ({
      days: value,
      reachedAt: value <= 7 ? `2026-10-${String(value).padStart(2, '0')}T01:00:00.000Z` : null,
    }));
    const items = calculateAchievements({
      activity: { ...activity, journal: { ...activity.journal, distinctDayMilestones: days } },
      resourceFacts: [],
    });
    expect(items).toHaveLength(21);
    expect(items.find((item) => item.definitionId === 'journal.days-7')).toMatchObject({
      status: 'EARNED',
      unlockedAt: '2026-10-07T01:00:00.000Z',
      progress: { current: 7, target: 7, unit: 'DISTINCT_DAY' },
    });
    expect(items.find((item) => item.definitionId === 'journal.streak-7-days')).toMatchObject({
      status: 'UNEARNED',
    });
    expect(items.find((item) => item.definitionId === 'journal.days-14')).toMatchObject({
      status: 'UNEARNED',
      unlockedAt: null,
    });
    expect(items.find((item) => item.definitionId === 'emotion.days-3')).toMatchObject({
      status: 'SOURCE_UNAVAILABLE',
      progress: null,
    });
  });

  it('deduplicates expanded resource rewards and uses their exact source threshold instants', () => {
    const facts = Array.from({ length: 14 }, (_, index) =>
      resource('VERIFIED_PRACTICE', `r-${index}`, `2026-10-${String(index + 1).padStart(2, '0')}`),
    );
    const completions = facts
      .slice(0, 7)
      .map((fact) => ({ ...fact, kind: 'RESOURCE_COMPLETION' as const }));
    const items = calculateAchievements({
      activity,
      resourceFacts: [...facts, ...facts, ...completions, ...completions],
    });
    expect(items.find((item) => item.definitionId === 'resource.variety-5')).toMatchObject({
      unlockedAt: '2026-10-05T02:00:00.000Z',
    });
    expect(items.find((item) => item.definitionId === 'resource.variety-7')).toMatchObject({
      unlockedAt: '2026-10-07T02:00:00.000Z',
    });
    expect(items.find((item) => item.definitionId === 'resource.practice-14-days')).toMatchObject({
      unlockedAt: '2026-10-14T02:00:00.000Z',
      progress: { current: 14, target: 14, unit: 'PRACTICE_DAY' },
    });
  });
  it('keeps domains separate and derives only frozen owner facts', () => {
    const items = calculateAchievements({
      activity,
      resourceFacts: [
        resource('RESOURCE_COMPLETION', 'resource-a', '2026-10-01'),
        resource('RESOURCE_COMPLETION', 'resource-b', '2026-10-02'),
        resource('RESOURCE_COMPLETION', 'resource-c', '2026-10-03'),
        resource('VERIFIED_PRACTICE', 'resource-a', '2026-10-01'),
        resource('VERIFIED_PRACTICE', 'resource-a', '2026-10-01'),
        resource('VERIFIED_PRACTICE', 'resource-b', '2026-10-04'),
        resource('VERIFIED_PRACTICE', 'resource-c', '2026-10-07'),
      ],
    });

    expect(
      items.find(({ definitionId }) => definitionId === 'journal.streak-3-days'),
    ).toMatchObject({ status: 'EARNED', unlockedAt: '2026-10-03T01:00:00.000Z' });
    expect(
      items.find(({ definitionId }) => definitionId === 'journal.streak-7-days'),
    ).toMatchObject({ status: 'UNEARNED', progress: { current: 3, target: 7 } });
    expect(
      items.find(({ definitionId }) => definitionId === 'emotion.first-check-in'),
    ).toMatchObject({ status: 'EARNED' });
    expect(items.find(({ definitionId }) => definitionId === 'resource.variety-3')).toMatchObject({
      status: 'EARNED',
      unlockedAt: '2026-10-03T02:00:00.000Z',
    });
    expect(
      items.find(({ definitionId }) => definitionId === 'resource.practice-3-days'),
    ).toMatchObject({ status: 'EARNED', progress: { current: 3, target: 3 } });
    expect(items.find(({ definitionId }) => definitionId === 'journey.new-chapter')).toMatchObject({
      status: 'DEFERRED',
      unlockedAt: null,
      evidenceClass: 'USER_CONFIRMED_JOURNEY',
    });
  });

  it('does not double-count same-resource completions or same-day practice edits', () => {
    const items = calculateAchievements({
      activity,
      resourceFacts: [
        resource('RESOURCE_COMPLETION', 'resource-a', '2026-10-01'),
        resource('RESOURCE_COMPLETION', 'resource-a', '2026-10-02'),
        resource('VERIFIED_PRACTICE', 'resource-a', '2026-10-01'),
        resource('VERIFIED_PRACTICE', 'resource-b', '2026-10-01'),
      ],
    });
    expect(
      items.find(({ definitionId }) => definitionId === 'resource.variety-3')?.progress,
    ).toEqual({
      current: 1,
      target: 3,
      unit: 'DISTINCT_RESOURCE',
    });
    expect(
      items.find(({ definitionId }) => definitionId === 'resource.practice-3-days')?.progress,
    ).toEqual({ current: 1, target: 3, unit: 'PRACTICE_DAY' });
  });

  it('earns the companion first message from its source instant only', () => {
    const item = (companion?: { firstMessageAt: string | null }) =>
      calculateAchievements({
        activity: { ...activity, ...(companion ? { companion } : {}) },
        resourceFacts: [],
      }).find(({ definitionId }) => definitionId === 'companion.first-message');

    expect(item({ firstMessageAt: '2026-10-05T03:00:00.000Z' })).toMatchObject({
      domain: 'COMPANION',
      title: 'Lời chào đầu tiên với Mầm',
      status: 'EARNED',
      unlockedAt: '2026-10-05T03:00:00.000Z',
      progress: { current: 1, target: 1, unit: 'EVENT' },
    });
    expect(item({ firstMessageAt: null })).toMatchObject({
      status: 'UNEARNED',
      unlockedAt: null,
      progress: { current: 0, target: 1, unit: 'EVENT' },
    });
    expect(item()).toMatchObject({ status: 'SOURCE_UNAVAILABLE', progress: null });
  });

  it('fails journal and emotion closed while preserving resource facts', () => {
    const items = calculateAchievements({
      activity: null,
      resourceFacts: [resource('RESOURCE_COMPLETION', 'resource-a', '2026-10-01')],
    });
    expect(
      items.filter(
        ({ domain }) =>
          domain === 'JOURNAL' || domain === 'EMOTION_CHECK_IN' || domain === 'COMPANION',
      ),
    ).toSatisfy((values) =>
      values.every(({ status, progress }) => status === 'SOURCE_UNAVAILABLE' && progress === null),
    );
    expect(
      items.find(({ definitionId }) => definitionId === 'resource.first-completion')?.status,
    ).toBe('EARNED');
  });
});
