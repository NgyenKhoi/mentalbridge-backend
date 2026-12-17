import type { VoiceHandoffPair } from "./voice-context-handoff.js";
import { VoiceLedgerError } from "./voice-ledger.js";

const MAX_PAIRS = 8;
const MAX_BYTES = 6000;
const INPUT_RESERVE_BYTES = 128;

const fits = (pairs: VoiceHandoffPair[], input = "") =>
  Buffer.byteLength(JSON.stringify(pairs), "utf8") +
    Buffer.byteLength(input, "utf8") +
    INPUT_RESERVE_BYTES <=
  MAX_BYTES;

export const recentVoicePairs = (pairs: VoiceHandoffPair[], input = "") => {
  const selected = pairs.slice(-MAX_PAIRS);
  while (selected.length && !fits(selected, input)) selected.shift();
  if (!fits(selected, input)) throw new VoiceLedgerError("INVALID_REQUEST");
  return selected;
};

export const trimSelectedText = (
  selectedText: VoiceHandoffPair[],
  currentCall: VoiceHandoffPair[],
  input = "",
) => {
  while (
    selectedText.length &&
    (selectedText.length + currentCall.length > MAX_PAIRS ||
      Buffer.byteLength(JSON.stringify({ selectedText, currentCall }), "utf8") +
        Buffer.byteLength(input, "utf8") +
        INPUT_RESERVE_BYTES >
        MAX_BYTES)
  )
    selectedText.shift();
};

export const prepareVoiceContext = (
  selectedText: VoiceHandoffPair[],
  currentCall: VoiceHandoffPair[],
  input = "",
) => {
  trimSelectedText(selectedText, currentCall, input);
  return recentVoicePairs(currentCall, input);
};
