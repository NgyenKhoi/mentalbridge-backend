import assert from "node:assert/strict";
import test from "node:test";
import type {
  ChatMessage,
  ContextKind,
  ConversationContextSources,
} from "./companion-chat.types.js";
import {
  conversationMemory,
  MAM_HISTORY_LIMITS,
  readableTurns,
} from "./conversation-history.js";

const texts = new Map<string, string>();
const message = (
  index: number,
  text: string,
  contextKinds: ContextKind[] = [],
): ChatMessage => {
  const messageId = `message-${String(index)}`;
  texts.set(messageId, text);
  return {
    messageId,
    role: index % 2 === 0 ? "USER" : "ASSISTANT",
    content: {
      ciphertext: Buffer.alloc(0),
      iv: Buffer.alloc(0),
      tag: Buffer.alloc(0),
      algorithm: "AES-256-GCM",
      keyId: "test",
    },
    createdAt: new Date(0),
    route: null,
    contextKinds,
  };
};
const decrypt = (value: ChatMessage) => texts.get(value.messageId) ?? "";
const allSelected: ConversationContextSources = {
  plan: true,
  diary: true,
  screening: true,
  resourceIds: ["11111111-1111-4111-8111-111111111111"],
};

void test("keeps at most the last 8 messages, oldest first", () => {
  const messages = Array.from({ length: 12 }, (_, index) =>
    message(index, `lượt ${String(index)}`),
  );
  const history = conversationMemory(messages, allSelected, decrypt).history;
  assert.deepEqual(
    history.map((turn) => turn.text),
    [4, 5, 6, 7, 8, 9, 10, 11].map((index) => `lượt ${String(index)}`),
  );
  assert.deepEqual(
    history.map((turn) => turn.role),
    [
      "USER",
      "ASSISTANT",
      "USER",
      "ASSISTANT",
      "USER",
      "ASSISTANT",
      "USER",
      "ASSISTANT",
    ],
  );
});

void test("drops the complete pair before decrypting when a context kind is no longer selected", () => {
  const messages = [
    message(0, "Hôm nay mình buồn"),
    message(1, "Từ nhật ký của bạn", ["JOURNAL"]),
    message(2, "Ừ"),
    message(3, "Theo kế hoạch", ["SUPPORT_PLAN"]),
  ];
  const history = conversationMemory(
    messages,
    { ...allSelected, diary: false },
    decrypt,
  ).history;
  assert.deepEqual(
    history.map((turn) => turn.text),
    ["Ừ", "Theo kế hoạch"],
  );
  const withdrawn: [ContextKind, ConversationContextSources][] = [
    ["SUPPORT_PLAN", { ...allSelected, plan: false }],
    ["REASSESSMENT", { ...allSelected, screening: false }],
    ["RESOURCE", { ...allSelected, resourceIds: [] }],
  ];
  for (const [kind, sources] of withdrawn)
    assert.deepEqual(
      conversationMemory([message(1, "bối cảnh", [kind])], sources, decrypt)
        .history,
      [],
    );
});

void test("keeps turns with empty kinds or still-selected kinds", () => {
  const messages = [
    message(0, "Chào"),
    message(1, "Có kế hoạch", ["SUPPORT_PLAN", "RESOURCE"]),
  ];
  assert.equal(
    conversationMemory(messages, allSelected, decrypt).history.length,
    2,
  );
});

void test("keeps the newest turns within 3000 UTF-8 bytes", () => {
  // "ệ" is 3 UTF-8 bytes, so 400 characters are 1200 bytes.
  const long = "ệ".repeat(400);
  const messages = [
    message(0, `cũ ${long}`),
    message(1, long),
    message(2, long),
    message(3, "mới nhất"),
  ];
  const history = conversationMemory(messages, allSelected, decrypt).history;
  assert.deepEqual(
    history.map((turn) => turn.text),
    [long, "mới nhất"],
  );
  assert.ok(
    history.reduce((sum, turn) => sum + Buffer.byteLength(turn.text), 0) <=
      3_000,
  );
});

void test("always keeps the newest complete pair even above the byte budget (MB-869)", () => {
  // A 900-character paid reply of "ệ" is 2700 bytes; with its user turn the pair exceeds 3000.
  const reply = "ệ".repeat(900);
  const question = "ệ".repeat(150);
  const messages = [
    message(0, "cũ"),
    message(1, "đáp cũ"),
    message(2, question),
    message(3, reply),
  ];
  assert.deepEqual(
    conversationMemory(messages, allSelected, decrypt).history.map(
      (turn) => turn.text,
    ),
    [question, reply],
  );
});

void test("an empty conversation gives no history", () => {
  assert.deepEqual(conversationMemory([], allSelected, decrypt).history, []);
});

void test("L1 memory excludes every personal kind on either side without decrypting it", () => {
  const empty = {
    plan: false,
    diary: false,
    screening: false,
    resourceIds: [],
  };
  for (const kind of [
    "JOURNAL",
    "SUPPORT_PLAN",
    "REASSESSMENT",
    "RESOURCE",
  ] as const) {
    for (const side of [0, 1]) {
      const pair = [
        message(0, "PRIVATE_USER"),
        message(1, "PRIVATE_ASSISTANT"),
      ];
      const tainted = pair[side];
      assert.ok(tainted);
      tainted.contextKinds = [kind];
      const calls: string[] = [];
      assert.deepEqual(
        conversationMemory(pair, empty, (row) => {
          calls.push(row.messageId);
          return decrypt(row);
        }),
        { history: [], kinds: [] },
      );
      assert.deepEqual(calls, []);
    }
  }
});

void test("returns the kinds of retained complete pairs and excludes orphan messages", () => {
  const rows = [
    message(0, "U", ["JOURNAL"]),
    message(1, "A", ["SUPPORT_PLAN"]),
    message(2, "orphan", ["RESOURCE"]),
  ];
  assert.deepEqual(conversationMemory(rows, allSelected, decrypt), {
    history: [
      { role: "USER", text: "U" },
      { role: "ASSISTANT", text: "A" },
    ],
    kinds: ["JOURNAL", "SUPPORT_PLAN"],
  });
});

void test("the Mầm v3 window keeps up to 20 messages within 16 KB of Vietnamese text (MB-846b)", () => {
  const short = Array.from({ length: 24 }, (_, index) =>
    message(index, `lượt ${String(index)}`),
  );
  const wide = conversationMemory(
    short,
    allSelected,
    decrypt,
    MAM_HISTORY_LIMITS,
  );
  assert.equal(wide.history.length, 20);
  assert.equal(wide.history[0]?.text, "lượt 4");
  // The default v2 window is unchanged.
  assert.equal(
    conversationMemory(short, allSelected, decrypt).history.length,
    8,
  );
  // 1,500-character Vietnamese replies (about 2 KB each in UTF-8) hit the byte cap first.
  const reply = "Tớ hiểu cảm giác đó, mình gỡ từng chuyện một nha. "
    .repeat(30)
    .slice(0, 1_500);
  const long = Array.from({ length: 20 }, (_, index) =>
    message(index + 100, index % 2 === 0 ? "Mình kể tiếp nè." : reply),
  );
  const capped = conversationMemory(
    long,
    allSelected,
    decrypt,
    MAM_HISTORY_LIMITS,
  );
  const bytes = capped.history.reduce(
    (sum, turn) => sum + Buffer.byteLength(turn.text, "utf8"),
    0,
  );
  assert.ok(capped.history.length >= 8 && capped.history.length < 20);
  assert.ok(bytes <= MAM_HISTORY_LIMITS.bytes);
  assert.equal(capped.history.at(-1)?.text, reply);
});

void test("readable turns never decrypt a pair whose personal context is not allowed", () => {
  const messages = [
    message(300, "Chào"),
    message(301, "Tớ nghe bạn."),
    message(302, "Nhật ký hôm qua"),
    message(303, "Theo nhật ký", ["JOURNAL"]),
  ];
  const decrypted: string[] = [];
  const turns = readableTurns(
    messages,
    { ...allSelected, diary: false },
    (value) => {
      decrypted.push(value.messageId);
      return decrypt(value);
    },
  );
  assert.deepEqual(decrypted, ["message-300", "message-301"]);
  assert.deepEqual(
    turns.map((turn) => turn.role),
    ["USER", "ASSISTANT", "USER", "ASSISTANT"],
  );
  assert.equal(turns[2]?.text, "(nội dung riêng tư không đọc)");
});
