import assert from "node:assert/strict";
import test from "node:test";
import { randomUUID } from "node:crypto";
import { ChatCrypto } from "../companion-chat/companion-chat.crypto.js";
import type { Conversation } from "../companion-chat/companion-chat.types.js";
import { loadConfiguration } from "../configuration/configuration.js";
import { VoiceContextHandoffs } from "./voice-context-handoff.js";
import type { VoiceSession } from "./voice-ledger.js";

const code = (expected: string) => (error: unknown) =>
  error instanceof Error && "code" in error && error.code === expected;
function fixture() {
  let now = new Date("2026-11-02T10:00:00Z");
  const config = loadConfiguration({
    NODE_ENV: "test",
    IDENTITY_JWT_ISSUER: "https://identity.test",
    IDENTITY_JWT_AUDIENCE: "test",
    IDENTITY_JWT_KEY_ID: "test",
    IDENTITY_JWT_PUBLIC_KEY: "test",
  });
  const crypto = new ChatCrypto(config),
    owner = randomUUID(),
    id = randomUUID();
  let row: Conversation | null = {
    _id: id,
    ownerAccountId: owner,
    title: "Synthetic",
    context: {
      sources: { plan: false, diary: false, screening: false, resourceIds: [] },
      updatedAt: now,
    },
    messages: [],
    createdAt: now,
    updatedAt: now,
    expiresAt: new Date(now.getTime() + 86400000),
  };
  const appends: {
    owner: string;
    conversation: string;
    voiceSessionId: string;
  }[] = [];
  const add = (user: string, assistant: string, privateContext = false) => {
    assert.ok(row);
    for (const [role, content] of [
      ["USER", user],
      ["ASSISTANT", assistant],
    ] as const) {
      const messageId = randomUUID();
      row.messages.push({
        messageId,
        role,
        content: crypto.encrypt(owner, id, messageId, content),
        createdAt: now,
        route: null,
        contextKinds: privateContext && role === "ASSISTANT" ? ["JOURNAL"] : [],
      });
    }
  };
  const create = () =>
    new VoiceContextHandoffs(
      config.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      {
        findConversation: (o, c) =>
          Promise.resolve(o === owner && c === id ? row : null),
        appendVoiceMessages: (o, c, voiceSessionId, messages, updatedAt) => {
          appends.push({ owner: o, conversation: c, voiceSessionId });
          if (
            row &&
            o === owner &&
            c === id &&
            !row.messages.some((m) => m.voiceSessionId === voiceSessionId) &&
            row.messages.length + messages.length <= 400
          ) {
            row.messages.push(...messages);
            row.updatedAt = updatedAt;
          }
          return Promise.resolve();
        },
      },
      crypto,
      () => now,
    );
  const handoffs = create();
  const session = (hash: string) =>
    ({
      voiceSessionId: randomUUID(),
      ownerId: owner,
      attemptId: randomUUID(),
      contextHandoffHash: hash,
      hardStopAt: new Date(now.getTime() + 300000),
    }) as VoiceSession;
  return {
    owner,
    id,
    add,
    crypto,
    appends,
    create,
    handoffs,
    session,
    row: () => row,
    remove: () => {
      row = null;
    },
    advance: (ms: number) => {
      now = new Date(now.getTime() + ms);
    },
  };
}

void test("handoff tickets carry no Text content and bind selected owner pairs once in RAM", async () => {
  const f = fixture();
  f.add("SYNTHETIC_TOPIC", "Mình đang lắng nghe.");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  assert.equal(ticket.selectedPairs, 1);
  assert.equal(
    Buffer.from(ticket.handoffToken.split(".")[0] ?? "", "base64url")
      .toString()
      .includes("SYNTHETIC_TOPIC"),
    false,
  );
  const prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken),
    session = f.session(prepared.hash);
  f.handoffs.bind(session, prepared);
  f.handoffs.bind(session);
  assert.deepEqual(f.handoffs.take(session).pairs, [
    { user: "SYNTHETIC_TOPIC", assistant: "Mình đang lắng nghe." },
  ]);
  assert.throws(() => f.handoffs.take(session), code("STALE_ATTEMPT"));
  await assert.rejects(
    f.handoffs.resolve(f.owner, ticket.handoffToken),
    code("STALE_ATTEMPT"),
  );
  f.handoffs.discard(session.voiceSessionId);
  assert.throws(() => {
    f.handoffs.bind(session);
  }, code("STALE_ATTEMPT"));
});

void test("an accepted same-session START can prepare its still-unbound seed without reseeding a bound session", async () => {
  const f = fixture();
  f.add("SYNTHETIC_TOPIC", "Synthetic answer");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  const first = await f.handoffs.resolveStart(f.owner, ticket.handoffToken);
  assert.ok(first);
  const session = f.session(first.hash);
  const acceptedRetry = await f.handoffs.resolveStart(
    f.owner,
    ticket.handoffToken,
    session,
  );
  assert.deepEqual(acceptedRetry, first);
  assert.ok(acceptedRetry);
  await assert.rejects(
    f.create().resolveStart(f.owner, ticket.handoffToken, session),
    code("STALE_ATTEMPT"),
  );
  f.handoffs.bind(session, acceptedRetry);
  f.handoffs.bind(session, first);
  assert.equal(
    await f.handoffs.resolveStart(f.owner, ticket.handoffToken, session),
    undefined,
  );
  assert.deepEqual(f.handoffs.take(session).pairs, [
    { user: "SYNTHETIC_TOPIC", assistant: "Synthetic answer" },
  ]);
  f.advance(120000);
  assert.equal(
    await f.handoffs.resolveStart(f.owner, ticket.handoffToken, session),
    undefined,
  );
  assert.throws(() => {
    f.handoffs.take(session);
  }, code("STALE_ATTEMPT"));
});

void test("wrong owner, tampering, deleted/expired chat and changed snapshot fail closed", async () => {
  const f = fixture();
  f.add("Chủ đề giả lập", "Mình đang lắng nghe.");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  await assert.rejects(
    f.handoffs.prepare(randomUUID(), f.id),
    code("SESSION_NOT_FOUND"),
  );
  await assert.rejects(
    f.handoffs.resolve(randomUUID(), ticket.handoffToken),
    code("INVALID_REQUEST"),
  );
  await assert.rejects(
    f.handoffs.resolve(f.owner, ticket.handoffToken + "x"),
    code("INVALID_REQUEST"),
  );
  f.add("Thay đổi", "Nội dung mới.");
  await assert.rejects(
    f.handoffs.resolve(f.owner, ticket.handoffToken),
    code("STALE_ATTEMPT"),
  );
  f.remove();
  await assert.rejects(
    f.handoffs.resolve(f.owner, ticket.handoffToken),
    code("SESSION_NOT_FOUND"),
  );
  const expired = fixture();
  expired.add("Chủ đề", "Nội dung.");
  expired.advance(86400000);
  await assert.rejects(
    expired.handoffs.prepare(expired.owner, expired.id),
    code("SESSION_NOT_FOUND"),
  );
});

void test("120-second expiry, process affinity and missing session RAM cannot silently recreate context", async () => {
  const f = fixture();
  f.add("Chủ đề", "Mình đang lắng nghe.");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  await assert.rejects(
    f.create().resolve(f.owner, ticket.handoffToken),
    code("STALE_ATTEMPT"),
  );
  f.advance(120000);
  await assert.rejects(
    f.handoffs.resolve(f.owner, ticket.handoffToken),
    code("INVALID_REQUEST"),
  );
  const hash = f.handoffs.reference(f.owner, ticket.handoffToken);
  assert.throws(() => {
    f.handoffs.bind(f.session(hash));
  }, code("STALE_ATTEMPT"));
});

void test("selection stops at private-context provenance before decrypting excluded messages", async () => {
  const f = fixture();
  f.add("EXCLUDED_PRIVATE_SOURCE", "Không được chuyển.", true);
  f.add("Chủ đề gần đây", "Mình lắng nghe.");
  f.add("Chủ đề cuối", "Bạn muốn chia sẻ thêm?");
  const ticket = await f.handoffs.prepare(f.owner, f.id),
    prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken);
  assert.equal(prepared.pairs.length, 2);
  assert.equal(JSON.stringify(prepared.pairs).includes("EXCLUDED"), false);
  f.add("Không chuyển", "Có nguồn cá nhân.", true);
  await assert.rejects(
    f.handoffs.prepare(f.owner, f.id),
    code("INVALID_REQUEST"),
  );
});

void test("oversized latest pair is not silently truncated or skipped to an older topic; disabled means no read", async () => {
  const f = fixture();
  f.add("Ngắn", "Mình nghe.");
  f.add("ắ".repeat(1400), "Mình nghe.");
  await assert.rejects(
    f.handoffs.prepare(f.owner, f.id),
    code("INVALID_REQUEST"),
  );
});

void test("preparation limits each owner to four live tickets and releases expired entries", async () => {
  const f = fixture();
  f.add("Synthetic topic", "Synthetic answer");
  for (let i = 0; i < 4; i += 1) await f.handoffs.prepare(f.owner, f.id);
  await assert.rejects(f.handoffs.prepare(f.owner, f.id), code("RATE_LIMITED"));
  f.advance(120000);
  assert.equal((await f.handoffs.prepare(f.owner, f.id)).selectedPairs, 1);
});

void test("the latest four complete pairs are preserved in questionnaire-independent conversation order", async () => {
  const f = fixture();
  for (let n = 1; n <= 6; n++)
    f.add(`Câu hỏi ${String(n)}`, `Trả lời ${String(n)}`);
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  const prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken);
  assert.equal(ticket.selectedPairs, 4);
  assert.deepEqual(
    prepared.pairs,
    [3, 4, 5, 6].map((n) => ({
      user: `Câu hỏi ${String(n)}`,
      assistant: `Trả lời ${String(n)}`,
    })),
  );
});

void test("three Vietnamese pairs around 1.9 KB fit whole, and UTF-8 JSON framing enforces the 4000-byte boundary", async () => {
  const f = fixture();
  const expected = [1, 2, 3].map((n) => ({
    user: `Câu ${String(n)} ${"ắ".repeat(100)}`,
    assistant: "Mình đang lắng nghe. ".repeat(12),
  }));
  for (const p of expected) f.add(p.user, p.assistant);
  const size = Buffer.byteLength(JSON.stringify(expected), "utf8");
  assert.ok(size > 1800 && size < 2200);
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  assert.equal(ticket.selectedPairs, 3);
  assert.deepEqual(
    (await f.handoffs.resolve(f.owner, ticket.handoffToken)).pairs,
    expected,
  );

  const boundary = fixture();
  const emptyPair = { user: "", assistant: "" };
  const exactPair = {
    ...emptyPair,
    user: "x".repeat(4000 - Buffer.byteLength(JSON.stringify([emptyPair]))),
  };
  boundary.add(exactPair.user, exactPair.assistant);
  assert.equal(
    (await boundary.handoffs.prepare(boundary.owner, boundary.id))
      .selectedPairs,
    1,
  );
  const over = fixture();
  over.add(exactPair.user + "ắ", exactPair.assistant);
  await assert.rejects(
    over.handoffs.prepare(over.owner, over.id),
    code("INVALID_REQUEST"),
  );
});

void test("an older oversized pair stops selection while newer complete pairs survive within 4000 bytes", async () => {
  const f = fixture();
  f.add("ắ".repeat(1000), "Nội dung trước");
  f.add("ắ".repeat(500), "Nội dung gần đây");
  f.add("Câu cuối", "Trả lời cuối");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  const prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken);
  assert.equal(ticket.selectedPairs, 2);
  assert.equal(prepared.pairs[0]?.user, "ắ".repeat(500));
  assert.ok(Buffer.byteLength(JSON.stringify(prepared.pairs)) <= 4000);
});

for (const kind of [
  "JOURNAL",
  "SUPPORT_PLAN",
  "REASSESSMENT",
  "RESOURCE",
] as const) {
  for (const role of ["USER", "ASSISTANT"] as const) {
    void test(`L2 never admits ${kind} on ${role} into Voice and excluded pairs are filtered before decryption`, async () => {
      const f = fixture();
      f.add("SYNTHETIC_PRIVATE_USER", "SYNTHETIC_PRIVATE_ASSISTANT");
      const row = f.row();
      assert.ok(row);
      for (const message of row.messages) {
        message.content.ciphertext = Buffer.alloc(0);
        message.contextKinds = message.role === role ? [kind] : [];
      }
      await assert.rejects(
        f.handoffs.prepare(f.owner, f.id),
        code("INVALID_REQUEST"),
      );
      f.add("SYNTHETIC_ORDINARY_USER", "SYNTHETIC_ORDINARY_ASSISTANT");
      const ticket = await f.handoffs.prepare(f.owner, f.id);
      const prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken);
      assert.equal(ticket.selectedPairs, 1);
      assert.deepEqual(prepared.pairs, [
        {
          user: "SYNTHETIC_ORDINARY_USER",
          assistant: "SYNTHETIC_ORDINARY_ASSISTANT",
        },
      ]);
    });
  }
}

void test("write-back appends spoken Voice pairs once, encrypted, marked VOICE, only to the owner's live conversation", async () => {
  const f = fixture();
  f.add("SYNTHETIC_TOPIC", "Mình đang lắng nghe.");
  const ticket = await f.handoffs.prepare(f.owner, f.id);
  const prepared = await f.handoffs.resolve(f.owner, ticket.handoffToken),
    session = f.session(prepared.hash);
  f.handoffs.bind(session, prepared);
  assert.equal(f.handoffs.take(session).conversation, f.id);
  const spoken = [
    { user: "Giọng nói một", assistant: "Mầm trả lời một." },
    { user: "Giọng nói hai", assistant: "Mầm trả lời hai." },
  ];
  await f.handoffs.writeBack(
    randomUUID(),
    f.id,
    session.voiceSessionId,
    spoken,
  );
  assert.equal(f.appends.length, 0);
  await f.handoffs.writeBack(f.owner, f.id, session.voiceSessionId, spoken);
  await f.handoffs.writeBack(f.owner, f.id, session.voiceSessionId, spoken);
  const row = f.row();
  assert.ok(row);
  assert.equal(f.appends.length, 1);
  const voice = row.messages.slice(2);
  assert.deepEqual(
    voice.map((message) => [
      message.role,
      f.crypto.decrypt(f.owner, f.id, message),
      message.channel,
      message.voiceSessionId,
      message.contextKinds.length,
    ]),
    [
      ["USER", "Giọng nói một", "VOICE", session.voiceSessionId, 0],
      ["ASSISTANT", "Mầm trả lời một.", "VOICE", session.voiceSessionId, 0],
      ["USER", "Giọng nói hai", "VOICE", session.voiceSessionId, 0],
      ["ASSISTANT", "Mầm trả lời hai.", "VOICE", session.voiceSessionId, 0],
    ],
  );
  assert.equal(JSON.stringify(voice).includes("Giọng nói"), false);
  assert.equal(row.messages[0]?.channel, undefined);

  for (let i = row.messages.length; i < 398; i += 2) f.add("Đầy", "Đầy.");
  await f.handoffs.writeBack(f.owner, f.id, randomUUID(), spoken);
  assert.equal(row.messages.length, 400);
  await f.handoffs.writeBack(f.owner, f.id, randomUUID(), spoken);
  assert.equal(row.messages.length, 400);
  assert.equal(f.appends.length, 2);
  f.advance(86400000);
  await f.handoffs.writeBack(f.owner, f.id, randomUUID(), spoken);
  assert.equal(f.appends.length, 2);
});
