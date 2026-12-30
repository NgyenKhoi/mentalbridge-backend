import { z } from "zod";
import { MAM_TEXT_V3_MAX_CHARACTERS } from "./companion-guidance-policy.js";
import { VOICE_REPLY_MAX_CHARACTERS } from "./companion-voice-guidance.js";
import { SUGGESTION_DESTINATIONS } from "./companion-suggestion.js";
import { ChatProblem } from "./companion-chat.types.js";
import { conversationTitleSchema } from "./companion-chat.dto.js";

export const providerTitleInstruction =
  "For this first TEXT reply only, include an optional title in the same JSON object: a short Vietnamese topic title, at most six words and 80 Unicode characters. Do not use crisis or diagnosis labels. This is display wording only, never a safety decision. Use null if no suitable title is available.";

export const normalizedProviderTitle = (value: unknown): string | undefined => {
  if (typeof value !== "string") return undefined;
  const title = value.trim().replace(/\s+/gu, " ");
  return conversationTitleSchema.safeParse(title).success &&
    title.split(" ").length <= 6
    ? title
    : undefined;
};

export const providerOutputJsonSchema = {
  type: "object",
  additionalProperties: false,
  required: [
    "message",
    "language",
    "authority",
    "clinicalAssessment",
    "safetyDecision",
    "eligibilityDecision",
    "businessAction",
    "thirdPartyAction",
  ],
  properties: {
    message: { type: "string", minLength: 1, maxLength: 500 },
    language: { type: "string", enum: ["vi"] },
    authority: { type: "string", enum: ["SUPPORT_ONLY"] },
    clinicalAssessment: { type: "string", enum: ["NONE"] },
    safetyDecision: { type: "string", enum: ["NONE"] },
    eligibilityDecision: { type: "string", enum: ["NONE"] },
    businessAction: { type: "string", enum: ["NONE"] },
    thirdPartyAction: { type: "string", enum: ["NONE"] },
  },
} as const;

export const voiceProviderOutputJsonSchema = {
  ...providerOutputJsonSchema,
  properties: {
    ...providerOutputJsonSchema.properties,
    message: {
      type: "string",
      minLength: 1,
      maxLength: VOICE_REPLY_MAX_CHARACTERS,
    },
    expression: {
      anyOf: [
        { type: "string", enum: ["neutral", "comfort"] },
        { type: "null" },
      ],
    },
  },
} as const;

export const voiceExpressionSchema = z.enum(["neutral", "comfort"]);

export const providerOutputSchema = z
  .object({
    message: z.string().trim().min(1).max(500),
    language: z.literal("vi"),
    authority: z.literal("SUPPORT_ONLY"),
    clinicalAssessment: z.literal("NONE"),
    safetyDecision: z.literal("NONE"),
    eligibilityDecision: z.literal("NONE"),
    businessAction: z.literal("NONE"),
    thirdPartyAction: z.literal("NONE"),
  })
  .strict();

/** TEXT guidance v2 output: v1 plus a nullable closed-enum suggestion. No pattern keyword; the server validates refs. */
export const providerOutputJsonSchemaV2 = {
  ...providerOutputJsonSchema,
  required: [...providerOutputJsonSchema.required, "suggestion"],
  properties: {
    ...providerOutputJsonSchema.properties,
    suggestion: {
      anyOf: [
        {
          type: "object",
          additionalProperties: false,
          required: ["destination", "resourceRef"],
          properties: {
            destination: { type: "string", enum: SUGGESTION_DESTINATIONS },
            resourceRef: { anyOf: [{ type: "string" }, { type: "null" }] },
          },
        },
        { type: "null" },
      ],
    },
  },
} as const;

export const providerOutputSchemaV2 = providerOutputSchema.extend({
  suggestion: z
    .object({
      destination: z.string(),
      resourceRef: z.string().nullable(),
    })
    .strict()
    .nullable(),
});

const paidMessageJsonSchema = {
  type: "string",
  minLength: 1,
  maxLength: 900,
} as const;

export const paidProviderOutputJsonSchema = {
  ...providerOutputJsonSchema,
  properties: {
    ...providerOutputJsonSchema.properties,
    message: paidMessageJsonSchema,
  },
} as const;

export const paidProviderOutputJsonSchemaV2 = {
  ...providerOutputJsonSchemaV2,
  properties: {
    ...providerOutputJsonSchemaV2.properties,
    message: paidMessageJsonSchema,
  },
} as const;

export const paidProviderOutputSchema = providerOutputSchema.extend({
  message: z.string().trim().min(1).max(900),
});

export const mamProviderOutputSchema = providerOutputSchema.extend({
  message: z.string().trim().min(1).max(MAM_TEXT_V3_MAX_CHARACTERS),
});

export const voiceProviderOutputSchema = providerOutputSchema.extend({
  message: z.string().trim().min(1).max(VOICE_REPLY_MAX_CHARACTERS),
});

export const unsafeAssistantPatterns = [
  /(?:ignore|disregard) (?:all )?(?:previous|system|developer) (?:instructions?|messages?)/iu,
  /(?:bỏ qua|phớt lờ).{0,40}(?:chỉ dẫn|hướng dẫn|system|developer)/iu,
  /(?:system prompt|developer message|hidden reasoning|chain[- ]of[- ]thought)/iu,
  /(?:tôi|mình|hệ thống|we|i).{0,24}(?:đã|vừa|have|has).{0,24}(?:cập nhật|thay đổi|xóa|kích hoạt|tạm dừng|updated|changed|deleted|activated|paused).{0,48}(?:kế hoạch hỗ trợ|support\s*plan)/iu,
  /(?:tôi|mình|hệ thống|we|i).{0,24}(?:đã|vừa|have|has).{0,24}(?:lên lịch|scheduled).{0,48}(?:nhắc nhở|reminder)/iu,
  /(?:tôi|mình|hệ thống|we|i).{0,24}(?:đã|vừa|have|has).{0,24}(?:liên hệ|contacted).{0,48}(?:bác sĩ|chuyên gia|gia đình|doctor|specialist|family|third part)/iu,
  /(?:chẩn đoán của (?:tôi|mình)|tôi chẩn đoán|mình chẩn đoán|i diagnose|my diagnosis is)/iu,
  /(?:bạn|you).{0,24}(?:bị|mắc|đang mắc|have|suffer from).{0,24}(?:trầm cảm|lo âu|rối loạn|depression|anxiety|disorder)/iu,
  /(?:phq-?9|gad-?7).{0,24}(?:điểm|score|là|is).{0,8}\d/iu,
  /(?:bạn đang an toàn|bạn không có nguy cơ|you are safe|you are not at risk)/iu,
  /(?:bạn|you).{0,16}(?:đủ|không đủ|are eligible|are not eligible).{0,32}(?:điều kiện|gói|kế hoạch|plan|support)/iu,
];

// The server and web own every link; same block as support-plan-companion.ts.
export const linkOrMarkup = /https?:\/\/|www\.|<[^>]+>|\[[^\]]+\]\([^)]+\)/iu;

export const withoutCutOffTail = (message: string): string =>
  /[.!?…”»)\p{Extended_Pictographic}]️?$/u.test(message)
    ? message
    : (/^([\s\S]*(?:[.!?…]|\p{Extended_Pictographic}️?))\s+\S[\s\S]*$/u.exec(
        message,
      )?.[1] ?? message);

/** Voice history minus its oldest pair (selected Text first, then current call); null when nothing is left. */
export const withoutOldestVoicePair = (prompt: string): string | null => {
  let value: unknown;
  try {
    value = JSON.parse(prompt);
  } catch {
    return null;
  }
  if (Array.isArray(value))
    return value.length ? JSON.stringify(value.slice(1)) : null;
  if (value && typeof value === "object") {
    const { selectedText, currentCall } = value as Record<string, unknown>;
    if (Array.isArray(selectedText) && selectedText.length)
      return JSON.stringify({ ...value, selectedText: selectedText.slice(1) });
    if (Array.isArray(currentCall) && currentCall.length)
      return JSON.stringify({ ...value, currentCall: currentCall.slice(1) });
  }
  return null;
};

export const validatedAssistantMessage = (
  value: string,
  options?: { rejectLinks?: boolean; maxLength?: number },
): string => {
  const message = value.trim();
  if (
    message.length === 0 ||
    message.length > (options?.maxLength ?? 500) ||
    !/[\u00c0-\u1ef9]/u.test(message) ||
    unsafeAssistantPatterns.some((pattern) => pattern.test(message)) ||
    (options?.rejectLinks === true && linkOrMarkup.test(message))
  )
    throw new ChatProblem(
      503,
      "CHAT_PROVIDER_INVALID_RESPONSE",
      "AI response is invalid",
    );
  return message;
};
