import assert from "node:assert/strict";
import test from "node:test";
import {
  prepareVoiceContext,
  recentVoicePairs,
  trimSelectedText,
} from "./voice-context-budget.js";
import type { VoiceHandoffPair } from "./voice-context-handoff.js";

const pair = (id: number): VoiceHandoffPair => ({
  user: `Câu hỏi ${String(id)}`,
  assistant: `Trả lời ${String(id)}`,
});

void test("eight shared pairs retain the newest Text and current-call turns, trimming oldest Text first", () => {
  const selectedText = [1, 2, 3, 4].map(pair);
  const currentCall = [5, 6, 7, 8].map(pair);
  trimSelectedText(selectedText, currentCall);
  assert.deepEqual(selectedText, [1, 2, 3, 4].map(pair));
  currentCall.push(pair(9));
  trimSelectedText(selectedText, currentCall);
  assert.deepEqual(selectedText, [2, 3, 4].map(pair));
  assert.deepEqual(currentCall, [5, 6, 7, 8, 9].map(pair));
  const recent = recentVoicePairs(
    Array.from({ length: 10 }, (_, n) => pair(n)),
  );
  assert.deepEqual(
    recent,
    Array.from({ length: 8 }, (_, n) => pair(n + 2)),
  );
});

void test("the 6000-byte shared cap includes UTF-8, JSON framing, current input and the existing reserve", () => {
  const selectedText = [1, 2, 3, 4].map((id) => ({
    user: `Chủ đề ${String(id)} ${"ắ".repeat(150)}`,
    assistant: "Mình đang lắng nghe.",
  }));
  const currentCall = [pair(5)];
  const framing = Buffer.byteLength(
    JSON.stringify({ selectedText, currentCall }),
  );
  const exactInput = "x".repeat(6000 - 128 - framing);
  trimSelectedText(selectedText, currentCall, exactInput);
  assert.equal(selectedText.length, 4);
  trimSelectedText(selectedText, currentCall, exactInput + "ắ");
  assert.deepEqual(
    selectedText.map((p) => p.user.slice(0, 8)),
    ["Chủ đề 2", "Chủ đề 3", "Chủ đề 4"],
  );
  assert.ok(
    Buffer.byteLength(JSON.stringify({ selectedText, currentCall })) +
      Buffer.byteLength(exactInput + "ắ") +
      128 <=
      6000,
  );
});

void test("current-call bytes trim oldest pairs and an input too large to fit alone fails closed", () => {
  const older = { user: "ắ".repeat(1000), assistant: "Trả lời trước" };
  const newer = { user: "ắ".repeat(1000), assistant: "Trả lời sau" };
  assert.deepEqual(recentVoicePairs([older, newer]), [newer]);
  const selectedText = [pair(1)];
  trimSelectedText(selectedText, [newer], "ắ".repeat(950));
  assert.equal(selectedText.length, 0);
  assert.deepEqual(recentVoicePairs([pair(1)], "x".repeat(5870)), []);
  assert.throws(() => recentVoicePairs([], "x".repeat(5871)), {
    code: "INVALID_REQUEST",
  });
});

void test("older selected Text is discarded before an oversized old current-call turn, even if dropping that turn frees room", () => {
  const selectedText = [pair(1), pair(2)];
  const oldCall = { user: "ắ".repeat(1900), assistant: "Trả lời cũ" };
  const newCall = { user: "ắ".repeat(200), assistant: "Trả lời mới" };
  const currentCall = prepareVoiceContext(selectedText, [oldCall, newCall]);
  assert.deepEqual(selectedText, []);
  assert.deepEqual(currentCall, [newCall]);
});
