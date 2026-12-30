import assert from "node:assert/strict";
import test from "node:test";
import { NotFoundException } from "@nestjs/common";

import type { ServiceConfiguration } from "../configuration/configuration.js";
import { JournalEncryption } from "./journal.encryption.js";
import { JournalService } from "./journal.service.js";
import type {
  Entry,
  JournalStore,
  MutationCommand,
  Revision,
} from "./journal.types.js";

// MB-1541 (MB-148 UTCID02): a non-owner can neither revise nor delete an entry.
class OwnerScopedStore implements JournalStore {
  readonly entries: Entry[] = [];
  readonly mutations: string[] = [];
  private owned(owner: string, id: string) {
    return this.entries.find(
      (entry) => entry.ownerAccountId === owner && entry._id === id,
    );
  }
  create(entry: Entry) {
    this.entries.push(entry);
    return Promise.resolve(entry);
  }
  find(owner: string, id: string) {
    return Promise.resolve(this.owned(owner, id) ?? null);
  }
  findByClientId(owner: string, id: string) {
    return Promise.resolve(
      this.entries.find(
        (entry) => entry.ownerAccountId === owner && entry.clientEntryId === id,
      ) ?? null,
    );
  }
  findByCommand(owner: string, keyHash: string) {
    return Promise.resolve(
      this.entries.find(
        (entry) =>
          entry.ownerAccountId === owner &&
          entry.commands.some((command) => command.keyHash === keyHash),
      ) ?? null,
    );
  }
  list() {
    return Promise.resolve({ rows: [], hasMore: false });
  }
  revise(
    owner: string,
    id: string,
    expected: number,
    revision: Revision,
    tags: string[],
    analysisState: Entry["analysisState"],
    command: MutationCommand,
  ) {
    const entry = this.owned(owner, id);
    if (!entry || entry.deleted || entry.currentRevision !== expected)
      return Promise.resolve(null);
    this.mutations.push(`revise:${owner}`);
    entry.currentRevision += 1;
    entry.revisions.push(revision);
    entry.tags = tags;
    entry.analysisState = analysisState;
    entry.commands.push(command);
    return Promise.resolve(entry);
  }
  tombstone(
    owner: string,
    id: string,
    deletedAt: Date,
    command: MutationCommand,
  ) {
    const entry = this.owned(owner, id);
    if (!entry || entry.deleted) return Promise.resolve(null);
    this.mutations.push(`tombstone:${owner}`);
    entry.deleted = true;
    entry.deletedAt = deletedAt;
    entry.commands.push(command);
    return Promise.resolve(entry);
  }
  deleteAnalyses(owner: string) {
    this.mutations.push(`deleteAnalyses:${owner}`);
    return Promise.resolve();
  }
}

const configuration = {
  JOURNAL_ENCRYPTION_KEY: Buffer.alloc(32, 1),
  JOURNAL_ENCRYPTION_KEY_ID: "single-key",
  JOURNAL_IDEMPOTENCY_HMAC_KEY: Buffer.alloc(32, 2),
} as ServiceConfiguration;
const owner = "11111111-1111-4111-8111-111111111111";
const otherOwner = "22222222-2222-4222-8222-222222222222";
const request = (
  body: unknown,
  account: string,
  key: string,
  revision?: number,
) => ({
  headers: {
    "idempotency-key": key,
    ...(revision ? { "if-match-revision": String(revision) } : {}),
  },
  principal: { accountId: account, roles: ["USER"] },
  body,
});

void test("MB-148 UTCID02 denies a non-owner edit and delete of a journal entry", async () => {
  const store = new OwnerScopedStore();
  const service = new JournalService(
    store,
    new JournalEncryption(configuration),
  );
  const created = await service.create(
    request(
      {
        clientEntryId: "33333333-3333-4333-8333-333333333333",
        occurredAt: "2026-01-01T00:00:00.000Z",
        content: { text: "owner private entry" },
        mood: "GOOD",
        tags: ["daily"],
      },
      owner,
      "owner-create-key-001",
    ),
  );

  await assert.rejects(
    () =>
      service.revise(
        request(
          { content: { text: "foreign edit" } },
          otherOwner,
          "foreign-revise-key-01",
          1,
        ),
        created.id,
      ),
    NotFoundException,
  );
  await assert.rejects(
    () =>
      service.remove(
        request({}, otherOwner, "foreign-delete-key-01"),
        created.id,
      ),
    NotFoundException,
  );

  assert.deepEqual(store.mutations, []);
  const unchanged = await service.detail(
    request({}, owner, "owner-detail-key-001"),
    created.id,
  );
  assert.equal(unchanged.content.text, "owner private entry");
  assert.equal(unchanged.currentRevision, 1);
});
