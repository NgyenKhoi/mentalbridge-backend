import assert from "node:assert/strict";
import test from "node:test";

import {
  NotificationActivityService,
  factualAchievementActivity,
  type NotificationActivityRepository,
} from "./notification-activity.js";

const OWNER = "3e2ae4c2-faa9-42c2-8a73-fae1c9362ca8";

void test("garden facts count distinct days without requiring a streak and preserve source instants after deduplication", () => {
  const activity = Array.from({ length: 14 }, (_, index) => ({
    localDate: `2026-09-${String(index * 2 + 1).padStart(2, "0")}`,
    occurredAt: new Date(Date.UTC(2026, 8, index * 2 + 1, 2)),
  }));
  const first = activity[0];
  assert.ok(first);
  const result = factualAchievementActivity(
    [...activity, first],
    "2026-10-01",
    true,
  );
  assert.equal(result.distinctDays, 14);
  assert.equal(result.longestStreak, 1);
  assert.deepEqual(result.distinctDayMilestones, [
    { days: 3, reachedAt: "2026-09-05T02:00:00.000Z" },
    { days: 7, reachedAt: "2026-09-13T02:00:00.000Z" },
    { days: 14, reachedAt: "2026-09-27T02:00:00.000Z" },
  ]);
  const corrected = factualAchievementActivity(
    activity.slice(1),
    "2026-10-01",
    true,
  );
  assert.equal(corrected.distinctDayMilestones?.[2]?.reachedAt, null);
  assert.equal(
    corrected.distinctDayMilestones[0]?.reachedAt,
    "2026-09-07T02:00:00.000Z",
  );
  assert.equal(
    "distinctDayMilestones" in
      factualAchievementActivity(activity, "2026-10-01"),
    false,
  );
});

void test("distinct-day unlocks follow record instants rather than backdated local-date order", () => {
  const result = factualAchievementActivity(
    [
      { localDate: "2026-09-10", occurredAt: new Date("2026-09-10T02:00:00Z") },
      { localDate: "2026-09-01", occurredAt: new Date("2026-09-12T02:00:00Z") },
      { localDate: "2026-09-11", occurredAt: new Date("2026-09-11T02:00:00Z") },
      { localDate: "2026-10-01", occurredAt: new Date("2026-09-01T02:00:00Z") },
    ],
    "2026-09-12",
    true,
  );
  assert.equal(result.distinctDays, 3);
  assert.equal(
    result.distinctDayMilestones?.[0]?.reachedAt,
    "2026-09-12T02:00:00.000Z",
  );
});

void test("derives bounded achievement facts once per local day with stable unlock instants", () => {
  const result = factualAchievementActivity(
    [
      {
        localDate: "2026-09-20",
        occurredAt: new Date("2026-09-20T02:00:00.000Z"),
      },
      {
        localDate: "2026-09-20",
        occurredAt: new Date("2026-09-20T03:00:00.000Z"),
      },
      {
        localDate: "2026-09-21",
        occurredAt: new Date("2026-09-21T02:00:00.000Z"),
      },
      {
        localDate: "2026-09-22",
        occurredAt: new Date("2026-09-22T02:00:00.000Z"),
      },
      {
        localDate: "2026-09-25",
        occurredAt: new Date("2026-09-25T02:00:00.000Z"),
      },
    ],
    "2026-09-25",
  );

  assert.deepEqual(result, {
    distinctDays: 4,
    longestStreak: 3,
    firstOccurredAt: "2026-09-20T02:00:00.000Z",
    streakMilestones: [
      { days: 3, reachedAt: "2026-09-22T02:00:00.000Z" },
      { days: 7, reachedAt: null },
    ],
  });
});

void test("keeps journal and emotion activity independent across a timezone boundary", async () => {
  let companionReads = 0;
  const repository: NotificationActivityRepository = {
    snapshot(ownerAccountId) {
      assert.equal(ownerAccountId, OWNER);
      return Promise.resolve({
        journalOccurredAt: [
          new Date("2026-09-23T17:30:00.000Z"),
          new Date("2026-09-24T18:00:00.000Z"),
        ],
        emotionActivity: [
          {
            localDate: "2026-09-23",
            occurredAt: new Date("2026-09-23T04:00:00.000Z"),
          },
          {
            localDate: "2026-09-24",
            occurredAt: new Date("2026-09-24T04:00:00.000Z"),
          },
        ],
      });
    },
    firstCompanionMessageAt(ownerAccountId) {
      assert.equal(ownerAccountId, OWNER);
      companionReads += 1;
      return Promise.resolve(new Date("2026-09-22T09:00:00.000Z"));
    },
  };
  const service = new NotificationActivityService(repository, {
    now: () => new Date("2026-09-24T18:30:00.000Z"),
  });

  const vietnam = await service.get(OWNER, "Asia/Ho_Chi_Minh");
  assert.equal(vietnam.asOfLocalDate, "2026-09-25");
  assert.equal("companion" in vietnam.achievementFacts, false);
  assert.equal(companionReads, 0);
  const withCompanion = await service.get(OWNER, "Asia/Ho_Chi_Minh", true);
  assert.deepEqual(
    (withCompanion.achievementFacts as { companion?: unknown }).companion,
    { firstMessageAt: "2026-09-22T09:00:00.000Z" },
  );
  assert.equal(companionReads, 1);
  assert.deepEqual(vietnam.journal, {
    completedToday: true,
    currentStreak: 2,
    longestStreak: 2,
  });
  assert.deepEqual(vietnam.emotionCheckIn, {
    completedToday: false,
    currentStreak: 2,
    longestStreak: 2,
  });

  const utc = await service.get(OWNER, "UTC");
  assert.equal(utc.asOfLocalDate, "2026-09-24");
  assert.deepEqual(utc.journal, {
    completedToday: true,
    currentStreak: 2,
    longestStreak: 2,
  });
});

void test("rejects an invalid timezone before reading activity", async () => {
  let reads = 0;
  const service = new NotificationActivityService(
    {
      snapshot() {
        reads += 1;
        return Promise.resolve({
          journalOccurredAt: [],
          emotionActivity: [],
        });
      },
      firstCompanionMessageAt: () => Promise.resolve(null),
    },
    { now: () => new Date("2026-09-24T00:00:00.000Z") },
  );

  await assert.rejects(service.get(OWNER, "Not/A_Timezone"));
  assert.equal(reads, 0);
});

void test("builds a constant number of date formatters however many journals exist", async (context) => {
  const formatter = context.mock.method(Intl, "DateTimeFormat");
  const callsFor = async (count: number) => {
    formatter.mock.resetCalls();
    await new NotificationActivityService(
      {
        snapshot: () =>
          Promise.resolve({
            journalOccurredAt: Array.from(
              { length: count },
              () => new Date("2026-09-23T17:30:00.000Z"),
            ),
            emotionActivity: [],
          }),
        firstCompanionMessageAt: () => Promise.resolve(null),
      },
      { now: () => new Date("2026-09-24T00:00:00.000Z") },
    ).get(OWNER, "Asia/Ho_Chi_Minh");
    return formatter.mock.callCount();
  };

  assert.equal(await callsFor(50), await callsFor(1));
});
