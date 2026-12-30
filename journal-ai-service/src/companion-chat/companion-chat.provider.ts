import { Injectable } from "@nestjs/common";
import { z } from "zod";
import { ProviderFailure } from "../llm-providers/llm-providers.js";
import {
  VoiceProviderFailure,
  providerUsage,
  voiceStopReason,
  type VoiceObserver,
} from "../llm-providers/voice-diagnostics.js";
import { authorizeVoiceInput } from "../llm-providers/bedrock-voice-token-budget.js";
import { VoiceJsonObjectArray } from "../llm-providers/voice-json-array.js";
import {
  bedrockConverseStreamUrl,
  readBedrockConverseStream,
} from "../llm-providers/bedrock-converse-stream.js";
import {
  companionMaxOutputTokens,
  effectiveBedrockRequestLimits,
} from "../llm-providers/bedrock-request-limits.js";
import {
  companionGuidanceSystem,
  companionReplyMaxCharacters,
  MAM_TEXT_V3_MAX_CHARACTERS,
  mamMemoryNoteSystem,
} from "./companion-guidance-policy.js";
import { VOICE_REPLY_MAX_CHARACTERS } from "./companion-voice-guidance.js";
import type { ProviderSuggestion } from "./companion-suggestion.js";
import {
  companionUserInput,
  type FriendInput,
} from "./companion-text-request.js";
import type { ResponseMode } from "./companion-response-mode.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type { ServicePlan } from "../model-routing/model-routing.js";
import {
  bedrockConverseRequest,
  bedrockConverseUrl,
  parseBedrockConverseResponse,
} from "../llm-providers/bedrock.js";
import {
  ChatProblem,
  type ChatProvider,
  type ChatRoute,
  type MinimizedContext,
  type ProviderReply,
  type ProviderSpeechUnit,
} from "./companion-chat.types.js";
import {
  mamProviderOutputSchema,
  normalizedProviderTitle,
  paidProviderOutputJsonSchema,
  paidProviderOutputJsonSchemaV2,
  paidProviderOutputSchema,
  providerOutputJsonSchema,
  providerOutputJsonSchemaV2,
  providerOutputSchema,
  providerOutputSchemaV2,
  providerTitleInstruction,
  validatedAssistantMessage,
  voiceExpressionSchema,
  voiceProviderOutputJsonSchema,
  voiceProviderOutputSchema,
  withoutCutOffTail,
  withoutOldestVoicePair,
} from "./companion-chat.provider-output.js";

export const selectCompanionProviderRoute = (
  configuration: ServiceConfiguration,
  plan: ServicePlan,
): Pick<
  ChatRoute,
  | "provider"
  | "model"
  | "providerApprovalVersion"
  | "routingPolicyVersion"
  | "promptVersion"
> => {
  if (configuration.PROVIDER_MODE === "DETERMINISTIC_FAKE")
    return {
      provider: "DETERMINISTIC_FAKE",
      model: "deterministic-companion-v1",
      providerApprovalVersion: "local-deterministic-v1",
      routingPolicyVersion: configuration.CHAT_ROUTING_POLICY_VERSION,
      promptVersion: "companion-chat-v1",
    };
  const configured =
    plan === "PREMIUM"
      ? configuration.PREMIUM_ROUTE
      : configuration.FREE_PLUS_ROUTE;
  if (!configured || !configuration.PROVIDER_APPROVAL_VERSION)
    throw new ChatProblem(
      503,
      "CHAT_ROUTE_UNAVAILABLE",
      "Approved AI route is unavailable",
    );
  return {
    provider: configured.provider,
    model: configured.model,
    providerApprovalVersion: configuration.PROVIDER_APPROVAL_VERSION,
    routingPolicyVersion: configuration.CHAT_ROUTING_POLICY_VERSION,
    promptVersion: "companion-chat-v1",
  };
};

@Injectable()
export class RoutedChatProvider implements ChatProvider {
  constructor(private readonly configuration: ServiceConfiguration) {}

  async reply(
    userMessage: string,
    context: MinimizedContext,
    route: Pick<ChatRoute, "provider" | "model">,
    options?: {
      signal?: AbortSignal;
      voice?: boolean;
      textHandoff?: boolean;
      voiceObserver?: VoiceObserver;
      onSpeechUnit?: (unit: ProviderSpeechUnit) => void;
      friend?: FriendInput;
      responseMode?: ResponseMode;
      plan?: ServicePlan;
      requestTitle?: boolean;
      assistantReplyNumber?: number;
      openingInstruction?: string;
      memoryNote?: boolean;
      onUsage?: (inputTokens: number, outputTokens: number) => void;
    },
  ): Promise<ProviderReply> {
    options?.signal?.throwIfAborted();
    const speechUnits = options?.onSpeechUnit;
    if (speechUnits && (!options.voice || route.provider !== "BEDROCK"))
      throw new VoiceProviderFailure("AUTHORITY_OR_STATE");
    const friend = options?.voice ? undefined : options?.friend;
    // The caller selects the mode once, so the preflight estimate and this request share it.
    const responseMode = friend ? options?.responseMode : undefined;
    const mamTextV3 = responseMode !== undefined;
    const plan = options?.voice ? undefined : options?.plan;
    const maxLength = mamTextV3
      ? MAM_TEXT_V3_MAX_CHARACTERS
      : options?.voice
        ? VOICE_REPLY_MAX_CHARACTERS
        : companionReplyMaxCharacters(plan);
    if (options?.voice && context.kinds.length !== 0)
      throw new VoiceProviderFailure("INVALID_RESPONSE");
    if (route.provider === "DETERMINISTIC_FAKE") {
      return {
        message: options?.memoryNote
          ? "Người dùng đã trò chuyện với Mầm ở cuộc trò chuyện này (ghi chú giả lập cục bộ)."
          : context.kinds.length === 0
            ? "Mình đang lắng nghe. Bạn muốn bắt đầu từ điều gì đang khiến bạn bận tâm nhất lúc này?"
            : "Mình đã xem phần bối cảnh bạn cho phép. Ta có thể chọn một bước nhỏ, phù hợp với kế hoạch hiện tại và điều bạn vừa chia sẻ.",
        inputTokens: Math.ceil(
          (userMessage.length + context.prompt.length) / 4,
        ),
        outputTokens: 32,
      };
    }
    let system = options?.memoryNote
      ? mamMemoryNoteSystem
      : companionGuidanceSystem({
          channel: options?.voice ? "VOICE" : "TEXT",
          ...(options?.voice && options.textHandoff
            ? { textHandoff: true }
            : {}),
          ...(options?.voice
            ? {
                replyStyle:
                  this.configuration.VOICE_PILOT?.replyStyle ?? "SUPPORTIVE",
              }
            : {}),
          ...(friend ? { friend: true } : {}),
          ...(responseMode ? { mamTextV3: true, responseMode } : {}),
          ...(plan ? { plan } : {}),
        });
    const requestTitle = options?.requestTitle === true && !options.voice;
    if (options?.openingInstruction && !options.voice)
      system += `\n${options.openingInstruction}`;
    if (speechUnits)
      system += `\nVoice speech units v1: return a JSON array of one or two independently complete JSON objects using the supplied item schema. Each object must contain an independently safe, complete Vietnamese sentence ending with sentence punctuation. Do not split a clause, word, safety instruction or clinical guidance between objects. Keep the first object at most about 400 characters so a long reply never stops halfway. All messages combined must fit ${String(VOICE_REPLY_MAX_CHARACTERS)} characters. These objects replace the single reply object format only; retain every knowledge, guidance, safety and authority restriction above. Do not promise or defer a necessary safety qualification to a later object. No prose or Markdown outside the array.`;
    if (requestTitle) system += `\n${providerTitleInstruction}`;
    let input = companionUserInput({
      message: userMessage,
      context,
      ...(friend ? { friend } : {}),
      ...(options?.assistantReplyNumber === undefined
        ? {}
        : { assistantReplyNumber: options.assistantReplyNumber }),
    });
    const coreOutputJsonSchema = options?.voice
      ? voiceProviderOutputJsonSchema
      : friend
        ? maxLength > 500
          ? paidProviderOutputJsonSchemaV2
          : providerOutputJsonSchemaV2
        : maxLength > 500
          ? paidProviderOutputJsonSchema
          : providerOutputJsonSchema;
    const boundedOutputJsonSchema = mamTextV3
      ? {
          ...coreOutputJsonSchema,
          properties: {
            ...coreOutputJsonSchema.properties,
            message: {
              ...coreOutputJsonSchema.properties.message,
              maxLength: MAM_TEXT_V3_MAX_CHARACTERS,
            },
          },
        }
      : coreOutputJsonSchema;
    const outputJsonSchema = requestTitle
      ? {
          ...boundedOutputJsonSchema,
          required:
            route.provider === "OPENAI"
              ? [...boundedOutputJsonSchema.required, "title"]
              : boundedOutputJsonSchema.required,
          properties: {
            ...boundedOutputJsonSchema.properties,
            title: { anyOf: [{ type: "string" }, { type: "null" }] },
          },
        }
      : options?.voice && route.provider === "OPENAI"
        ? {
            ...coreOutputJsonSchema,
            required: [...coreOutputJsonSchema.required, "expression"],
          }
        : boundedOutputJsonSchema;
    const temperature = friend ? 0.7 : 0.2;
    const wireOutputJsonSchema = speechUnits
      ? { type: "array", minItems: 1, maxItems: 2, items: outputJsonSchema }
      : outputJsonSchema;
    const providerId: string = route.provider;
    if (
      !options?.voice &&
      !["GEMINI", "OPENAI", "BEDROCK"].includes(providerId)
    )
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_UNAVAILABLE",
        "AI provider is unavailable",
      );
    if (
      !options?.voice &&
      providerId === "BEDROCK" &&
      !this.configuration.BEDROCK_API_KEY
    )
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_UNAVAILABLE",
        "AI provider is unavailable",
      );
    let response: Response;
    let streamSignal: AbortSignal | undefined;
    try {
      if (providerId === "GEMINI") {
        response = await fetch(
          new URL(
            `/v1beta/models/${encodeURIComponent(route.model.replace(/^models\//, ""))}:generateContent`,
            this.configuration.GEMINI_BASE_URL,
          ),
          {
            method: "POST",
            headers: {
              "content-type": "application/json",
              "x-goog-api-key": this.configuration.GEMINI_API_KEY ?? "",
            },
            body: JSON.stringify({
              systemInstruction: { parts: [{ text: system }] },
              contents: [{ role: "user", parts: [{ text: input }] }],
              generationConfig: {
                responseMimeType: "application/json",
                responseJsonSchema: outputJsonSchema,
                temperature,
                maxOutputTokens: companionMaxOutputTokens,
              },
            }),
            signal: options?.signal
              ? AbortSignal.any([
                  options.signal,
                  AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS),
                ])
              : AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS),
          },
        );
      } else if (providerId === "OPENAI") {
        response = await fetch(
          new URL("/v1/responses", this.configuration.OPENAI_BASE_URL),
          {
            method: "POST",
            headers: {
              "content-type": "application/json",
              authorization: `Bearer ${this.configuration.OPENAI_API_KEY ?? ""}`,
            },
            body: JSON.stringify({
              model: route.model,
              store: false,
              instructions: system,
              input,
              max_output_tokens: companionMaxOutputTokens,
              text: {
                format: {
                  type: "json_schema",
                  name: "mentalbridge_companion_reply",
                  strict: true,
                  schema: outputJsonSchema,
                },
              },
            }),
            signal: options?.signal
              ? AbortSignal.any([
                  options.signal,
                  AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS),
                ])
              : AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS),
          },
        );
      } else if (providerId === "BEDROCK") {
        if (!this.configuration.BEDROCK_API_KEY)
          throw new Error("Bedrock credentials are unavailable");
        const limits = effectiveBedrockRequestLimits(
          this.configuration,
          options?.voice === true,
        );
        const boundedVoice = limits.inputGuardEnabled;
        const requestSignal = options?.signal
          ? AbortSignal.any([
              options.signal,
              AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS),
            ])
          : AbortSignal.timeout(this.configuration.PROVIDER_TIMEOUT_MS);
        if (boundedVoice) {
          if (route.model !== "global.anthropic.claude-sonnet-4-6")
            throw new Error("Voice pilot route unavailable");
          system += `\nReturn the JSON ${speechUnits ? "array" : "object"} directly, without Markdown code fences or surrounding prose.\nRequired JSON schema:\n${JSON.stringify(wireOutputJsonSchema)}`;
          options?.voiceObserver?.({ phase: "provider_prompt_prepared" });
          let voicePrompt = context.prompt;
          for (;;) {
            try {
              await authorizeVoiceInput(
                this.configuration.BEDROCK_API_KEY,
                system,
                input,
                requestSignal,
                options?.voiceObserver,
              );
              break;
            } catch (error) {
              // Over the cap: drop the oldest history pair and count again; system and safety text never shrink.
              const trimmed =
                error instanceof VoiceProviderFailure &&
                error.code === "INPUT_BUDGET_EXCEEDED"
                  ? withoutOldestVoicePair(voicePrompt)
                  : null;
              if (trimmed === null) throw error;
              voicePrompt = trimmed;
              input = companionUserInput({
                message: userMessage,
                context: { ...context, prompt: voicePrompt },
              });
            }
          }
        }
        const request = bedrockConverseRequest(
          system,
          input,
          wireOutputJsonSchema,
          "mentalbridge_companion_reply",
          limits.outputTokenLimit,
          temperature,
        );
        const { outputConfig, ...plainRequest } = request;
        const requestBody = JSON.stringify(
          boundedVoice ? plainRequest : { ...plainRequest, outputConfig },
        );
        options?.voiceObserver?.({ phase: "bedrock_request_body_prepared" });
        options?.voiceObserver?.({ phase: "bedrock_requested" });
        if (speechUnits) streamSignal = requestSignal;
        response = await fetch(
          streamSignal
            ? bedrockConverseStreamUrl(
                this.configuration.BEDROCK_REGION,
                route.model,
              )
            : bedrockConverseUrl(
                this.configuration.BEDROCK_REGION,
                route.model,
              ),
          {
            method: "POST",
            headers: {
              "content-type": "application/json",
              authorization: `Bearer ${this.configuration.BEDROCK_API_KEY}`,
            },
            body: requestBody,
            signal: requestSignal,
            ...(streamSignal ? { redirect: "error" as const } : {}),
          },
        );
      } else {
        throw new Error("Unsupported AI provider");
      }
    } catch (error) {
      if (options?.voice)
        throw error instanceof VoiceProviderFailure
          ? error
          : new VoiceProviderFailure(
              options.signal?.aborted
                ? "ABORTED"
                : error instanceof Error && error.name === "TimeoutError"
                  ? "TIMEOUT"
                  : "TRANSPORT",
            );
      throw new ProviderFailure(
        "RETRYABLE",
        error instanceof Error &&
          (error.name === "TimeoutError" || error.name === "AbortError")
          ? "TIMEOUT"
          : "UNAVAILABLE",
        {},
        { cause: error },
      );
    }
    if (!response.ok && options?.voice)
      throw new VoiceProviderFailure(
        response.status >= 500 ? "HTTP_5XX" : "HTTP_4XX",
      );
    if (!response.ok)
      throw new ProviderFailure(
        response.status === 429 || response.status >= 500
          ? "RETRYABLE"
          : "PERMANENT",
        "UNAVAILABLE",
        { httpStatus: response.status },
      );
    if (options?.voice && route.provider === "BEDROCK")
      options.voiceObserver?.({ phase: "bedrock_response_received" });
    let body: unknown;
    const spokenUnits: ProviderSpeechUnit[] = [];
    const unitCollector = speechUnits
      ? new VoiceJsonObjectArray((value) => {
          if (!value || typeof value !== "object" || Array.isArray(value))
            throw new VoiceProviderFailure("OUTPUT_SCHEMA_INVALID");
          const { expression: rawExpression, ...rest } = value as Record<
            string,
            unknown
          >;
          const parsed = voiceProviderOutputSchema.safeParse(rest);
          if (!parsed.success)
            throw new VoiceProviderFailure("OUTPUT_SCHEMA_INVALID");
          let message: string;
          try {
            message = validatedAssistantMessage(parsed.data.message, {
              rejectLinks: true,
              maxLength: VOICE_REPLY_MAX_CHARACTERS,
            });
            if (
              Buffer.from(message, "utf8").toString("utf8") !== message ||
              !/[.!?…]$/u.test(message)
            )
              throw new Error();
            validatedAssistantMessage(
              [...spokenUnits.map((unit) => unit.message), message].join(" "),
              { rejectLinks: true, maxLength: VOICE_REPLY_MAX_CHARACTERS },
            );
          } catch {
            throw new VoiceProviderFailure("OUTPUT_SAFETY_REJECTED");
          }
          const unit: ProviderSpeechUnit = {
            message,
            expression:
              voiceExpressionSchema.safeParse(rawExpression).data ?? "neutral",
          };
          spokenUnits.push(unit);
          speechUnits(unit);
        })
      : undefined;
    try {
      body = streamSignal
        ? await readBedrockConverseStream(
            response,
            streamSignal,
            options?.voiceObserver,
            // streamSignal is set only for speech units, so the collector always exists here.
            (text) => {
              unitCollector?.accept(text);
            },
          )
        : await response.json();
    } catch (error) {
      if (error instanceof VoiceProviderFailure) throw error;
      if (options?.voice && route.provider === "BEDROCK")
        throw new VoiceProviderFailure("RESPONSE_ENVELOPE_INVALID");
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_INVALID_RESPONSE",
        "AI response is invalid",
      );
    }
    if (options?.voice && route.provider === "BEDROCK")
      options.voiceObserver?.({ phase: "bedrock_response_body_received" });
    if (
      !options?.voice &&
      options?.onUsage &&
      body &&
      typeof body === "object"
    ) {
      const raw = body as Record<string, unknown>;
      const usage =
        raw[route.provider === "GEMINI" ? "usageMetadata" : "usage"];
      const reported =
        usage && typeof usage === "object"
          ? (usage as Record<string, unknown>)
          : {};
      const reportedInput =
        reported[
          route.provider === "GEMINI"
            ? "promptTokenCount"
            : route.provider === "OPENAI"
              ? "input_tokens"
              : "inputTokens"
        ];
      const reportedOutput =
        reported[
          route.provider === "GEMINI"
            ? "candidatesTokenCount"
            : route.provider === "OPENAI"
              ? "output_tokens"
              : "outputTokens"
        ];
      if (
        typeof reportedInput === "number" &&
        Number.isSafeInteger(reportedInput) &&
        reportedInput >= 0 &&
        typeof reportedOutput === "number" &&
        Number.isSafeInteger(reportedOutput) &&
        reportedOutput >= 0
      )
        options.onUsage(reportedInput, reportedOutput);
      else
        options.onUsage(
          Math.ceil((system.length + input.length) / 4),
          Math.ceil(JSON.stringify(body).length / 4),
        );
    }
    if (options?.voice && route.provider === "BEDROCK") {
      if (!streamSignal)
        options.voiceObserver?.({
          phase: "provider_usage",
          ...providerUsage(body),
        });
      const stopReason = voiceStopReason(body);
      options.voiceObserver?.({
        phase: "bedrock_output_validation",
        stopReason,
      });
      if (stopReason === "MAX_TOKENS")
        throw new VoiceProviderFailure("OUTPUT_TOKEN_LIMIT");
      if (stopReason !== "END_TURN")
        throw new VoiceProviderFailure("UNEXPECTED_STOP_REASON");
    }
    let message: string | undefined;
    let inputTokens: number | null = null;
    let outputTokens: number | null = null;
    const responseProvider: string = route.provider;
    if (responseProvider === "GEMINI") {
      const parsed = z
        .object({
          candidates: z
            .array(
              z.object({
                content: z.object({
                  parts: z.array(z.object({ text: z.string() })),
                }),
              }),
            )
            .min(1),
        })
        .safeParse(body);
      if (parsed.success)
        message = parsed.data.candidates[0]?.content.parts
          .map((part) => part.text)
          .join("");
    } else if (responseProvider === "OPENAI") {
      const parsed = z
        .object({
          output: z.array(
            z.object({
              content: z
                .array(
                  z.object({
                    type: z.string(),
                    text: z.string().optional(),
                  }),
                )
                .optional(),
            }),
          ),
        })
        .safeParse(body);
      if (parsed.success)
        message = parsed.data.output
          .flatMap((item) => item.content ?? [])
          .find((item) => item.type === "output_text")?.text;
    } else if (responseProvider === "BEDROCK") {
      const parsed = parseBedrockConverseResponse(body);
      if (!parsed && options?.voice)
        throw new VoiceProviderFailure("RESPONSE_ENVELOPE_INVALID");
      message = parsed?.text;
      inputTokens = parsed?.inputTokens ?? null;
      outputTokens = parsed?.outputTokens ?? null;
    } else {
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_UNAVAILABLE",
        "AI provider is unavailable",
      );
    }
    let output: unknown;
    if (unitCollector) {
      unitCollector.finish();
      if (inputTokens === null || outputTokens === null)
        throw new VoiceProviderFailure("RESPONSE_ENVELOPE_INVALID");
      const joined = spokenUnits.map((unit) => unit.message).join(" ");
      options?.voiceObserver?.({ phase: "bedrock_response_validated" });
      return {
        message: joined,
        expression: spokenUnits[0]?.expression ?? "neutral",
        inputTokens,
        outputTokens,
        usageSource: "PROVIDER" as const,
      };
    }
    try {
      if (options?.voice && responseProvider === "BEDROCK" && message) {
        const fenced = /^```(?:json)?\s*\r?\n([\s\S]*?)\r?\n```$/iu.exec(
          message.trim(),
        );
        if (fenced) message = fenced[1];
      }
      output = message ? JSON.parse(message) : undefined;
    } catch {
      if (options?.voice && responseProvider === "BEDROCK")
        throw new VoiceProviderFailure("OUTPUT_JSON_INVALID");
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_INVALID_RESPONSE",
        "AI response is invalid",
      );
    }
    let expression: ProviderReply["expression"];
    if (
      options?.voice &&
      output &&
      typeof output === "object" &&
      !Array.isArray(output)
    ) {
      const { expression: rawExpression, ...rest } = output as Record<
        string,
        unknown
      >;
      expression =
        voiceExpressionSchema.safeParse(rawExpression).data ?? "neutral";
      output = rest;
    }
    let title: string | undefined;
    if (
      !options?.voice &&
      output &&
      typeof output === "object" &&
      !Array.isArray(output)
    ) {
      const { title: rawTitle, ...rest } = output as Record<string, unknown>;
      title = normalizedProviderTitle(rawTitle);
      output = rest;
    }
    let suggestion: ProviderSuggestion | null = null;
    if (
      friend &&
      output &&
      typeof output === "object" &&
      !Array.isArray(output)
    ) {
      const { suggestion: rawSuggestion, ...rest } = output as Record<
        string,
        unknown
      >;
      suggestion =
        providerOutputSchemaV2.shape.suggestion.safeParse(rawSuggestion).data ??
        null;
      output = rest;
    }
    const parsedOutput = (
      mamTextV3
        ? mamProviderOutputSchema
        : options?.voice
          ? voiceProviderOutputSchema
          : maxLength > 500
            ? paidProviderOutputSchema
            : providerOutputSchema
    ).safeParse(output);
    if (!parsedOutput.success) {
      if (options?.voice && responseProvider === "BEDROCK")
        throw new VoiceProviderFailure("OUTPUT_SCHEMA_INVALID");
      throw new ChatProblem(
        503,
        "CHAT_PROVIDER_INVALID_RESPONSE",
        "AI response is invalid",
      );
    }
    let normalized: string;
    try {
      normalized = validatedAssistantMessage(parsedOutput.data.message, {
        maxLength,
        rejectLinks: friend !== undefined || options?.voice === true,
      });
    } catch (error) {
      if (options?.voice && responseProvider === "BEDROCK")
        throw new VoiceProviderFailure("OUTPUT_SAFETY_REJECTED");
      throw error;
    }
    if (options?.voice && route.provider === "BEDROCK")
      options.voiceObserver?.({ phase: "bedrock_response_validated" });
    return {
      message: friend ? withoutCutOffTail(normalized) : normalized,
      ...(options?.voice ? { expression: expression ?? "neutral" } : {}),
      inputTokens: inputTokens ?? Math.ceil((system.length + input.length) / 4),
      outputTokens: outputTokens ?? Math.ceil(normalized.length / 4),
      ...(options?.voice
        ? {
            usageSource:
              inputTokens !== null && outputTokens !== null
                ? ("PROVIDER" as const)
                : ("ESTIMATED" as const),
          }
        : {}),
      ...(friend ? { suggestion } : {}),
      ...(title === undefined ? {} : { title }),
    };
  }
}
