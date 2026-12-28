import assert from "node:assert/strict";
import { createRequire } from "node:module";
import test from "node:test";
import { MongoClient } from "mongodb";
import { MongoMemoryServer } from "mongodb-memory-server";

import type { ServiceConfiguration } from "../configuration/configuration.js";
import {
  MongoNotificationActivityRepository,
  NotificationActivityService,
} from "./notification-activity.js";

const { cursorIndex } = createRequire(import.meta.url)(
  "../../migrations/003_journal_replay_snapshots_and_cursor_index.cjs",
) as { cursorIndex: Record<string, 1 | -1> };

const OWNER = "46639739-07ca-44a4-bf18-0fffdbe0f92a";
const OTHER_OWNER = "a67d9b98-1d92-4302-b53e-683ff3142969";

void test("recomputes owner-isolated factual activity from real MongoDB", async () => {
  const externalUri = process.env.JOURNAL_INTEGRATION_MONGODB_URI;
  const mongo = externalUri ? undefined : await MongoMemoryServer.create();
  const uri = externalUri ?? mongo?.getUri();
  assert.ok(uri);
  const databaseName = externalUri
    ? `notification_activity_verify_${String(Date.now())}`
    : "notification_activity_integration";
  const client = new MongoClient(uri);
  const database = client.db(databaseName);
  const repository = new MongoNotificationActivityRepository({
    MONGODB_URI: uri,
    MONGODB_DATABASE: databaseName,
    MONGODB_CONNECTION_TIMEOUT_MS: 2_000,
  } as ServiceConfiguration);

  try {
    await client.connect();
    await database.collection("journal_entries").createIndex(cursorIndex, {
      name: "journal_entries_owner_cursor_idx",
    });
    const journalRows = [
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-20T18:00:00.000Z"),
        deleted: false,
      },
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-21T18:00:00.000Z"),
        deleted: false,
        encryptedContent: "must-not-be-returned",
      },
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-22T18:00:00.000Z"),
        deleted: false,
      },
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-23T01:00:00.000Z"),
        deleted: false,
      },
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-23T15:00:00.000Z"),
        deleted: false,
      },
      {
        ownerAccountId: OWNER,
        occurredAt: new Date("2026-09-23T16:00:00.000Z"),
        deleted: true,
      },
      {
        ownerAccountId: OTHER_OWNER,
        occurredAt: new Date("2026-09-20T18:00:00.000Z"),
        deleted: false,
      },
    ];
    await database.collection("journal_entries").insertMany(
      journalRows.map((row, index) => ({
        ...row,
        cursor: {
          sortOccurredAt: row.occurredAt,
          sortCreatedAt: row.occurredAt,
          entryId: String(index),
        },
      })),
    );
    await database.collection("emotion_check_ins").insertMany([
      {
        ownerAccountId: OWNER,
        localDate: "2026-09-22",
        createdAt: new Date("2026-09-22T01:00:00.000Z"),
        deleted: false,
        encryptedNote: "must-not-be-returned",
      },
      {
        ownerAccountId: OWNER,
        localDate: "2026-09-24",
        createdAt: new Date("2026-09-24T01:00:00.000Z"),
        deleted: false,
        revisions: [{ revision: 1 }, { revision: 2 }],
      },
      {
        ownerAccountId: OWNER,
        localDate: "2026-09-23",
        createdAt: new Date("2026-09-23T01:00:00.000Z"),
        deleted: true,
      },
      {
        ownerAccountId: OTHER_OWNER,
        localDate: "2026-09-23",
        createdAt: new Date("2026-09-23T01:00:00.000Z"),
        deleted: false,
      },
    ]);

    const message = (role: string, createdAt: string) => ({
      role,
      createdAt: new Date(createdAt),
      content: "must-not-be-returned",
    });
    await database.collection("ai_companion_conversations").insertMany([
      { ownerAccountId: OWNER, messages: [] },
      {
        ownerAccountId: OWNER,
        messages: [
          message("USER", "2026-09-23T03:00:00.000Z"),
          message("ASSISTANT", "2026-09-23T03:00:01.000Z"),
        ],
      },
      {
        ownerAccountId: OWNER,
        messages: [
          message("ASSISTANT", "2026-09-21T03:00:00.000Z"),
          message("USER", "2026-09-22T03:00:00.000Z"),
          message("USER", "2026-09-24T03:00:00.000Z"),
        ],
      },
      {
        ownerAccountId: OTHER_OWNER,
        messages: [message("USER", "2026-09-01T03:00:00.000Z")],
      },
    ]);
    assert.deepEqual(
      await repository.firstCompanionMessageAt(OWNER),
      new Date("2026-09-22T03:00:00.000Z"),
    );
    assert.equal(
      await repository.firstCompanionMessageAt(
        "5f0c1a52-0d1e-4c7c-9b77-2f1f2f0f3a11",
      ),
      null,
    );

    const service = new NotificationActivityService(repository, {
      now: () => new Date("2026-09-24T12:00:00.000Z"),
    });
    await database.command({ profile: 2 });
    const result = await service.get(OWNER, "Asia/Ho_Chi_Minh");
    await database.command({ profile: 0 });
    const journalRead = await database
      .collection("system.profile")
      .findOne({ op: "query", ns: `${databaseName}.journal_entries` });
    assert.equal(
      journalRead?.planSummary,
      "IXSCAN { ownerAccountId: 1, deleted: 1, cursor.sortOccurredAt: -1, cursor.sortCreatedAt: -1, cursor.entryId: 1 }",
    );
    assert.equal(journalRead.docsExamined, 0);

    assert.deepEqual(result, {
      asOfLocalDate: "2026-09-24",
      timezone: "Asia/Ho_Chi_Minh",
      journal: {
        completedToday: false,
        currentStreak: 3,
        longestStreak: 3,
      },
      emotionCheckIn: {
        completedToday: true,
        currentStreak: 1,
        longestStreak: 1,
      },
      achievementFacts: {
        ownerAccountId: OWNER,
        journal: {
          distinctDays: 3,
          longestStreak: 3,
          firstOccurredAt: "2026-09-20T18:00:00.000Z",
          streakMilestones: [
            { days: 3, reachedAt: "2026-09-22T18:00:00.000Z" },
            { days: 7, reachedAt: null },
          ],
        },
        emotionCheckIn: {
          distinctDays: 2,
          longestStreak: 1,
          firstOccurredAt: "2026-09-22T01:00:00.000Z",
          streakMilestones: [
            { days: 3, reachedAt: null },
            { days: 7, reachedAt: null },
          ],
        },
      },
      interpretation: "FACTUAL_ACTIVITY_NOT_ADHERENCE_OR_RECOVERY",
    });
    assert.equal(
      JSON.stringify(result).includes("must-not-be-returned"),
      false,
    );
    const garden = await service.get(OWNER, "Asia/Ho_Chi_Minh", true, true);
    assert.deepEqual(garden.achievementFacts.journal.distinctDayMilestones, [
      { days: 3, reachedAt: "2026-09-22T18:00:00.000Z" },
      { days: 7, reachedAt: null },
      { days: 14, reachedAt: null },
    ]);
    assert.equal(
      garden.achievementFacts.emotionCheckIn.distinctDayMilestones?.[0]
        ?.reachedAt,
      null,
    );
    assert.equal(
      JSON.stringify(garden).includes("must-not-be-returned"),
      false,
    );
  } finally {
    await repository.onApplicationShutdown();
    await database.dropDatabase();
    await client.close();
    await mongo?.stop();
  }
});
