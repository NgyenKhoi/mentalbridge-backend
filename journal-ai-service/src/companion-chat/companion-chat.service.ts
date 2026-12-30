import {
  BadRequestException,
  HttpException,
  Inject,
  Injectable,
  Logger,
  NotFoundException,
} from "@nestjs/common";
import { randomUUID } from "node:crypto";
import { ProviderFailure } from "../llm-providers/llm-providers.js";
import { companionMaxOutputTokens } from "../llm-providers/bedrock-request-limits.js";
import {
  companionGuidanceSystem,
  MAM_CRISIS_REPLY,
  MAM_MEMORY_NOTE_MAX_CHARACTERS,
  MAM_MEMORY_NOTE_VERSION,
  MAM_TEXT_V3_MAX_CHARACTERS,
  mamMemoryNoteSystem,
} from "./companion-guidance-policy.js";
import { resolveSuggestion } from "./companion-suggestion.js";
import {
  companionUserInput,
  estimateInputTokens,
  type FriendInput,
  type PreviousConversation,
} from "./companion-text-request.js";
import {
  conversationMemory,
  readableTurns,
  MAM_HISTORY_LIMITS,
  MAM_NOTE_TRANSCRIPT_LIMITS,
} from "./conversation-history.js";
import { crisisCue, selectResponseMode } from "./companion-response-mode.js";
import { ResourceCatalog } from "./resource-catalog.js";
import {
  ConsentUnavailableError,
  assertAiContextProcessingConsent,
  type ConsentClient,
} from "../analysis/ai-consent.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type {
  EntitlementClient,
  EntitlementDecision,
} from "../model-routing/model-routing.js";
import {
  type ChatCommand,
  type ChatContextAssembler,
  type ChatMessage,
  ChatProblem,
  type ChatProvider,
  type ChatRepository,
  type ChatRequest,
  type ChatRoute,
  CLOCK,
  type CompanionClock,
  CONSENT,
  CONTEXT,
  type Conversation,
  type ConversationContext,
  type ConversationContextSources,
  type ConversationSummary,
  ENTITLEMENT,
  type GeneratedReply,
  type MinimizedContext,
  PROVIDER,
  type ProviderReply,
  type RenameTitleResult,
  REPOSITORY,
  type SendResult,
} from "./companion-chat.types.js";
import {
  bearer,
  conversationContextSchema,
  type ConversationOpening,
  createConversationSchema,
  defaultConversationTitle,
  header,
  idempotencyKey,
  renameTitleSchema,
  requestOwner,
  sendMessageSchema,
  uuid,
} from "./companion-chat.dto.js";
import {
  linkOrMarkup,
  normalizedProviderTitle,
  providerTitleInstruction,
  unsafeAssistantPatterns,
  validatedAssistantMessage,
} from "./companion-chat.provider-output.js";
import { ChatCrypto, digest } from "./companion-chat.crypto.js";
import { selectCompanionProviderRoute } from "./companion-chat.provider.js";

const sendLimitMs = 24_000;

// No send can complete after its limit, so a RUNNING command this old has lost its process.
const abandonedSendMs = 2 * sendLimitMs;

const openingInstruction: Record<ConversationOpening, string> = {
  FROM_JOURNAL:
    "Open the conversation: the user just finished a journal entry. Write 2–4 short sentences: first name, in your own words and without quoting the entry, one feeling that keeps coming back in it; then normalise it as something anyone carrying that would find draining, never the user's weakness; then ask one specific question about a detail of the entry. No advice, no feature. Tone example only, never copy it: “Tớ đọc nhật ký của bạn rồi nè. Cả bài bạn cứ phải gồng cho vừa lòng mọi người, đọc tới đâu tớ thấy đuối tới đó. Ai mà phải gồng hoài như vậy cũng mệt, đâu phải do bạn yếu. Trong mấy lần phải gồng đó, lần nào làm bạn tủi nhất?”",
  FROM_RESULT:
    "Open the conversation after a mild screening result: greet warmly, say once in your own words that tớ is here with them, then ask one open question about what has been weighing on them lately. No score, no diagnosis, no advice.",
};

const plainOpeningInstruction =
  "Open the conversation warmly in 2–4 short sentences and ask one open question about what has been weighing on the user lately; no advice, feature, score, diagnosis or claim about their private records.";

const openingSignal = "The user has opened this conversation.";

const canInitializeTitle = (conversation: Conversation): boolean =>
  (conversation.messages.length === 0 ||
    (conversation.messages.length === 1 &&
      conversation.messages[0]?.role === "ASSISTANT")) &&
  !Object.hasOwn(conversation, "encryptedTitle") &&
  conversation.title === defaultConversationTitle;

const emptySources = (): ConversationContextSources => ({
  plan: false,
  diary: false,
  screening: false,
  resourceIds: [],
});

const hasPersonalSelection = (sources: ConversationContextSources) =>
  sources.plan ||
  sources.diary ||
  sources.screening ||
  sources.resourceIds.length > 0;

// A deep Mầm v3 reply (up to 1500 characters) needs longer generation than a 10 s attempt allows.
export const providerAttemptMs = (mamTextV3: boolean): number =>
  mamTextV3 ? 18_000 : 10_000;

// Room kept for up to three notes in the reply request (3 × 400 characters of Vietnamese, bytes/4).
const MEMORY_BLOCK_TOKENS = 1_000;

/** About 6 s for note generation, leaving the reply about 12 s of the 24 s send deadline; 0 or less skips notes. */
export const noteGenerationMs = (sendDeadline: number, now: number): number =>
  Math.min(6_000, sendDeadline - now - 12_000);

/** A long note keeps its whole sentences up to the limit (the real model overshot 350 once in 9 runs); none fit means no note. */
export const memoryNoteWithinLimit = (note: string): string | null => {
  const characters = Array.from(note);
  if (characters.length <= MAM_MEMORY_NOTE_MAX_CHARACTERS) return note;
  const head = characters.slice(0, MAM_MEMORY_NOTE_MAX_CHARACTERS).join("");
  const end = Math.max(head.lastIndexOf(". "), head.lastIndexOf("; "));
  return end > 0 ? head.slice(0, end + 1) : null;
};

const localDate = (instant: Date, timezone: string): string => {
  const parts = new Intl.DateTimeFormat("en-CA", {
    timeZone: timezone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(instant);
  const pick = (type: string) =>
    parts.find((part) => part.type === type)?.value;
  const year = pick("year");
  const month = pick("month");
  const day = pick("day");
  if (!year || !month || !day) throw new Error("Unable to resolve local date");
  return `${year}-${month}-${day}`;
};

const nextLocalDay = (instant: Date, timezone: string): Date => {
  const today = localDate(instant, timezone);
  let low = instant.getTime();
  let high = low + 30 * 60 * 60 * 1_000;
  while (high - low > 1_000) {
    const middle = Math.floor((low + high) / 2);
    if (localDate(new Date(middle), timezone) === today) low = middle;
    else high = middle;
  }
  return new Date(high);
};

const publicConversation = (
  crypto: ChatCrypto,
  conversation: Conversation,
) => ({
  conversationId: conversation._id,
  ...crypto.title(conversation),
  context: {
    sources: conversation.context.sources,
    updatedAt: conversation.context.updatedAt.toISOString(),
  },
  createdAt: conversation.createdAt.toISOString(),
  updatedAt: conversation.updatedAt.toISOString(),
  expiresAt: conversation.expiresAt.toISOString(),
  messages: conversation.messages.map((message) => ({
    messageId: message.messageId,
    role: message.role,
    content: crypto.decrypt(
      conversation.ownerAccountId,
      conversation._id,
      message,
    ),
    createdAt: message.createdAt.toISOString(),
    contextKinds: message.contextKinds,
    suggestion: crypto.decryptSuggestion(
      conversation.ownerAccountId,
      conversation._id,
      message,
    ),
    ...(message.channel ? { channel: message.channel } : {}),
    ...(message.safetyReply ? { safetyReply: true } : {}),
  })),
});

const publicConversationSummary = (
  crypto: ChatCrypto,
  conversation: ConversationSummary,
) => ({
  conversationId: conversation._id,
  ...crypto.title(conversation),
  createdAt: conversation.createdAt.toISOString(),
  updatedAt: conversation.updatedAt.toISOString(),
  expiresAt: conversation.expiresAt.toISOString(),
});

@Injectable()
export class CompanionChatService {
  private readonly crypto: ChatCrypto;
  private readonly logger = new Logger(CompanionChatService.name);

  constructor(
    @Inject(REPOSITORY) private readonly repository: ChatRepository,
    @Inject(CONSENT) private readonly consent: ConsentClient,
    @Inject(ENTITLEMENT) private readonly entitlement: EntitlementClient,
    @Inject(CONTEXT) private readonly context: ChatContextAssembler,
    @Inject(PROVIDER) private readonly provider: ChatProvider,
    @Inject(CLOCK) private readonly clock: CompanionClock,
    private readonly configuration: ServiceConfiguration,
    private readonly catalog: Pick<
      ResourceCatalog,
      "items"
    > = new ResourceCatalog(configuration),
  ) {
    this.crypto = new ChatCrypto(configuration);
  }

  async create(request: ChatRequest) {
    const owner = requestOwner(request);
    const body = createConversationSchema.safeParse(request.body ?? {});
    if (!body.success) throw new BadRequestException();
    const now = this.clock.now();
    const conversation: Conversation = {
      _id: randomUUID(),
      ownerAccountId: owner,
      title: defaultConversationTitle,
      context: {
        sources: emptySources(),
        updatedAt: now,
      },
      messages: [],
      createdAt: now,
      updatedAt: now,
      expiresAt: new Date(
        now.getTime() + this.configuration.CHAT_RETENTION_DAYS * 86_400_000,
      ),
    };
    if (body.data.title !== undefined)
      conversation.encryptedTitle = this.crypto.encryptTitle(
        owner,
        conversation._id,
        body.data.title,
      );
    await this.repository.createConversation(conversation);
    if (!body.data.opening)
      return publicConversation(this.crypto, conversation);
    try {
      const authorization = await this.consent.snapshot(
        bearer(request),
        request.id ?? randomUUID(),
      );
      if (authorization.context.authorized) {
        const sources = {
          ...emptySources(),
          [body.data.opening === "FROM_JOURNAL" ? "diary" : "screening"]: true,
        };
        await this.context.assemble(
          owner,
          bearer(request),
          request.id ?? randomUUID(),
          sources,
        );
        await this.repository.updateConversationContext(
          owner,
          conversation._id,
          {
            sources,
            updatedAt: this.clock.now(),
          },
        );
      }
      await this.send(
        {
          ...request,
          headers: { ...request.headers, "idempotency-key": randomUUID() },
          body: { message: openingSignal },
        },
        conversation._id,
        body.data.opening,
      );
    } catch {
      this.logger.warn("CHAT_OPENING_FAILED");
    }
    const current = await this.repository
      .findConversation(owner, conversation._id)
      .catch(() => null);
    return publicConversation(this.crypto, current ?? conversation);
  }

  async list(request: ChatRequest) {
    const owner = requestOwner(request);
    const rows = await this.repository.listConversations(owner);
    return {
      items: rows.map((row) => publicConversationSummary(this.crypto, row)),
    };
  }

  async get(request: ChatRequest, conversationId: string) {
    const owner = requestOwner(request);
    if (!uuid.safeParse(conversationId).success)
      throw new BadRequestException();
    const row = await this.repository.findConversation(owner, conversationId);
    if (!row) throw new NotFoundException();
    return publicConversation(this.crypto, row);
  }

  async delete(request: ChatRequest, conversationId: string) {
    const owner = requestOwner(request);
    if (!uuid.safeParse(conversationId).success)
      throw new BadRequestException();
    if (!(await this.repository.deleteConversation(owner, conversationId)))
      throw new NotFoundException();
  }

  async updateContext(request: ChatRequest, conversationId: string) {
    const owner = requestOwner(request);
    if (!uuid.safeParse(conversationId).success)
      throw new BadRequestException();
    const parsed = conversationContextSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    if (!(await this.repository.findConversation(owner, conversationId)))
      throw new NotFoundException();
    if (hasPersonalSelection(parsed.data.sources)) {
      const correlationId = request.id ?? randomUUID();
      await assertAiContextProcessingConsent(
        this.consent,
        bearer(request),
        correlationId,
      );
      await this.context.assemble(
        owner,
        bearer(request),
        correlationId,
        parsed.data.sources,
      );
      await assertAiContextProcessingConsent(
        this.consent,
        bearer(request),
        correlationId,
      );
    }
    const context: ConversationContext = {
      sources: parsed.data.sources,
      updatedAt: this.clock.now(),
    };
    const conversation = await this.repository.updateConversationContext(
      owner,
      conversationId,
      context,
    );
    if (!conversation) throw new NotFoundException();
    return publicConversation(this.crypto, conversation);
  }

  async send(
    request: ChatRequest,
    conversationId: string,
    opening?: ConversationOpening,
  ): Promise<SendResult> {
    const owner = requestOwner(request);
    if (!uuid.safeParse(conversationId).success)
      throw new BadRequestException();
    const parsed = sendMessageSchema.safeParse(request.body);
    const rawKey = idempotencyKey.safeParse(header(request, "idempotency-key"));
    if (!parsed.success || !rawKey.success) throw new BadRequestException();
    const conversation = await this.repository.findConversation(
      owner,
      conversationId,
    );
    if (!conversation) throw new NotFoundException();
    if (conversation.messages.length >= 400)
      throw new ChatProblem(
        409,
        "CHAT_CONVERSATION_LIMIT_REACHED",
        "Start a new conversation to continue",
      );
    const keyHash = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      rawKey.data,
    );
    const fingerprint = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      JSON.stringify({ conversationId, body: parsed.data }),
    );
    const replay = await this.repository.findCommand(owner, keyHash);
    if (replay) return this.replay(replay, fingerprint);

    const now = this.clock.now();
    const sendDeadline = Date.now() + sendLimitMs;
    const command: ChatCommand = {
      _id: randomUUID(),
      ownerAccountId: owner,
      conversationId,
      keyHash,
      fingerprint,
      state: "RUNNING",
      response: null,
      failureCode: null,
      failureStatus: null,
      failureTitle: null,
      createdAt: now,
      updatedAt: now,
      expiresAt: conversation.expiresAt,
    };
    try {
      await this.repository.beginCommand(command);
    } catch (error) {
      const concurrent = await this.repository.findCommand(owner, keyHash);
      if (concurrent) return this.replay(concurrent, fingerprint);
      throw error;
    }

    const safety = !opening && crisisCue(parsed.data.message);
    let decision: EntitlementDecision;
    try {
      const consent = await this.consent.snapshot(
        bearer(request),
        request.id ?? randomUUID(),
      );
      if (!consent.chat.authorized)
        throw new ChatProblem(
          403,
          "AI_CONSENT_REQUIRED",
          "AI processing consent is required",
        );
      // ADR 0050: a send without L2 purges the notes; a crisis reply does not wait for it.
      if (safety && !consent.context.authorized)
        void this.repository.purgeMemoryNotes(owner).catch(() => {
          this.logger.warn("CHAT_MEMORY_PURGE_FAILED");
        });
      decision = await this.entitlement.current(
        bearer(request),
        request.id ?? randomUUID(),
      );
    } catch (error) {
      const failure = this.failure(
        error,
        "CONSENT_OR_ENTITLEMENT_UNAVAILABLE",
        "Authorization is unavailable",
      );
      await this.repository.fail(
        command,
        failure.code,
        failure.status,
        failure.title,
      );
      if (error instanceof HttpException) throw error;
      if (error instanceof ConsentUnavailableError)
        throw new ChatProblem(
          503,
          "CONSENT_OR_ENTITLEMENT_UNAVAILABLE",
          "Consent is unavailable",
        );
      throw new ChatProblem(
        503,
        "CONSENT_OR_ENTITLEMENT_UNAVAILABLE",
        "Authorization is unavailable",
      );
    }

    const day = localDate(now, this.configuration.CHAT_DEFAULT_TIMEZONE);
    const resetAt = nextLocalDay(now, this.configuration.CHAT_DEFAULT_TIMEZONE);
    const answerLimit =
      decision.packageCode === "FREE"
        ? this.configuration.CHAT_FREE_DAILY_ANSWERS
        : decision.packageCode === "PLUS"
          ? this.configuration.CHAT_PLUS_DAILY_ANSWERS
          : this.configuration.CHAT_PREMIUM_FAIR_USE_DAILY_ANSWERS;
    const tokenBudget =
      decision.packageCode === "FREE"
        ? this.configuration.CHAT_FREE_DAILY_TOKEN_BUDGET
        : decision.packageCode === "PLUS"
          ? this.configuration.CHAT_PLUS_DAILY_TOKEN_BUDGET
          : this.configuration.CHAT_PREMIUM_DAILY_TOKEN_BUDGET;
    let reserved: { successfulAnswers: number; usedTokens: number };
    try {
      reserved = await this.repository.reserve(
        owner,
        command._id,
        day,
        now.toISOString().slice(0, 16),
        decision.packageCode,
        answerLimit,
        this.configuration.CHAT_RATE_LIMIT_PER_MINUTE,
        tokenBudget,
        new Date(resetAt.getTime() + 7 * 86_400_000),
        new Date(now.getTime() - abandonedSendMs),
      );
    } catch (error) {
      const failure = this.failure(
        error,
        "CHAT_LIMIT_UNAVAILABLE",
        "Chat limit is unavailable",
      );
      await this.repository
        .fail(command, failure.code, failure.status, failure.title)
        .catch(() => {
          this.logger.warn("CHAT_COMMAND_FAIL_NOT_RECORDED");
        });
      if (error instanceof HttpException) throw error;
      this.logger.warn("CHAT_LIMIT_UNAVAILABLE");
      throw new ChatProblem(503, failure.code, failure.title);
    }

    let delivered: SendResult;
    try {
      const requestTitle = !opening && canInitializeTitle(conversation);
      // The fixed crisis text needs no model, context or catalogue, so none of them may delay or block it.
      const generated: GeneratedReply = safety
        ? {
            assistant: MAM_CRISIS_REPLY,
            contextKinds: [],
            route: null,
            suggestion: null,
          }
        : await this.generate(
            request,
            conversation,
            parsed.data.message,
            opening,
            command,
            decision,
            tokenBudget,
            sendDeadline,
            requestTitle,
          );
      const { assistant, contextKinds, route, suggestion } = generated;
      const createdAt = this.clock.now();
      const userMessageId = randomUUID();
      const assistantMessageId = randomUUID();
      const userMessage: ChatMessage = {
        messageId: userMessageId,
        role: "USER",
        content: this.crypto.encrypt(
          owner,
          conversationId,
          userMessageId,
          parsed.data.message,
        ),
        createdAt,
        route: null,
        contextKinds,
      };
      const assistantMessage: ChatMessage = {
        messageId: assistantMessageId,
        role: "ASSISTANT",
        content: this.crypto.encrypt(
          owner,
          conversationId,
          assistantMessageId,
          assistant,
        ),
        createdAt,
        route,
        contextKinds,
        ...(safety ? { safetyReply: true as const } : {}),
        ...(suggestion
          ? {
              suggestion: this.crypto.encryptSuggestion(
                owner,
                conversationId,
                assistantMessageId,
                suggestion,
              ),
            }
          : {}),
      };
      const remaining = Math.max(
        0,
        answerLimit - reserved.successfulAnswers - 1,
      );
      const result: SendResult = {
        conversationId,
        userMessageId,
        assistantMessageId,
        assistant,
        createdAt: createdAt.toISOString(),
        contextKinds,
        quota: {
          plan: decision.packageCode,
          policyVersion: "companion-quota-v2",
          remaining: decision.packageCode === "PREMIUM" ? null : remaining,
          resetAt: resetAt.toISOString(),
          limitDisplayed: decision.packageCode !== "PREMIUM",
        },
        suggestion,
        ...(safety ? { safetyReply: true as const } : {}),
      };
      // The replay snapshot is plaintext; the suggestion lives only on the encrypted message.
      if (Date.now() >= sendDeadline)
        throw new ChatProblem(
          503,
          "CHAT_PROVIDER_UNAVAILABLE",
          "AI provider is unavailable",
        );
      await this.repository.complete(
        command,
        opening ? null : userMessage,
        assistantMessage,
        { ...result, suggestion: null },
        sendDeadline,
        requestTitle
          ? this.crypto.encryptTitle(
              owner,
              conversationId,
              normalizedProviderTitle(generated.title) ??
                Array.from(parsed.data.message).slice(0, 40).join(""),
            )
          : undefined,
      );
      delivered = result;
    } catch (error) {
      const failure = this.failure(
        error,
        "CHAT_PROVIDER_UNAVAILABLE",
        "AI Companion is temporarily unavailable",
      );
      await this.repository.fail(
        command,
        failure.code,
        failure.status,
        failure.title,
      );
      if (error instanceof HttpException) throw error;
      if (error instanceof ConsentUnavailableError)
        throw new ChatProblem(
          503,
          "CONSENT_OR_ENTITLEMENT_UNAVAILABLE",
          "Consent is unavailable",
        );
      throw new ChatProblem(503, failure.code, failure.title);
    }
    const titleRemainingMs = sendDeadline - Date.now();
    if (titleRemainingMs <= 0) return delivered;
    let titleTimeout: NodeJS.Timeout | undefined;
    try {
      return await Promise.race([
        this.withTitle(owner, delivered),
        new Promise<SendResult>((resolve) => {
          titleTimeout = setTimeout(() => {
            resolve(delivered);
          }, titleRemainingMs);
        }),
      ]);
    } finally {
      clearTimeout(titleTimeout);
    }
  }

  async rename(
    request: ChatRequest,
    conversationId: string,
  ): Promise<RenameTitleResult> {
    const owner = requestOwner(request);
    const parsed = renameTitleSchema.safeParse(request.body);
    const rawKey = idempotencyKey.safeParse(request.headers["idempotency-key"]);
    const ifMatch = request.headers["if-match"];
    if (
      !uuid.safeParse(conversationId).success ||
      !parsed.success ||
      !rawKey.success ||
      typeof ifMatch !== "string" ||
      !/^"[A-Za-z0-9_-]{43}"$/u.test(ifMatch)
    )
      throw new BadRequestException();
    const now = this.clock.now();
    const keyHash = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      `rename-title:${rawKey.data}`,
    );
    const fingerprint = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      JSON.stringify({
        operation: "RENAME_TITLE",
        conversationId,
        title: parsed.data.title,
        ifMatch,
      }),
    );
    try {
      const conversation = await this.repository.findConversation(
        owner,
        conversationId,
      );
      if (!conversation || conversation.expiresAt <= now)
        throw new NotFoundException();
      const previous = await this.repository.findCommand(owner, keyHash);
      if (previous) return this.replayRename(previous, fingerprint);
      if (`"${this.crypto.titleVersion(conversation)}"` !== ifMatch)
        throw new ChatProblem(
          412,
          "CHAT_TITLE_VERSION_CONFLICT",
          "Conversation title has changed",
        );
      const encryptedTitle = this.crypto.encryptTitle(
        owner,
        conversationId,
        parsed.data.title,
      );
      const result: RenameTitleResult = {
        conversationId,
        title: parsed.data.title,
        titleVersion: this.crypto.titleVersion({
          ...conversation,
          title: defaultConversationTitle,
          encryptedTitle,
        }),
      };
      const command: ChatCommand = {
        _id: randomUUID(),
        ownerAccountId: owner,
        conversationId,
        keyHash,
        fingerprint,
        state: "SUCCEEDED",
        response: null,
        failureCode: null,
        failureStatus: null,
        failureTitle: null,
        createdAt: now,
        updatedAt: now,
        expiresAt: conversation.expiresAt,
      };
      command.response = {
        operation: "RENAME_TITLE",
        encryptedResult: this.crypto.encryptRenameResult(
          owner,
          conversationId,
          command._id,
          result,
        ),
      };
      await this.repository.renameTitle(command, conversation, encryptedTitle);
      return result;
    } catch (error) {
      let completed: ChatCommand | null;
      try {
        completed = await this.repository.findCommand(owner, keyHash);
        if (completed) {
          const conversation = await this.repository.findConversation(
            owner,
            conversationId,
          );
          if (!conversation || conversation.expiresAt <= this.clock.now())
            throw new NotFoundException();
        }
      } catch (recoveryError) {
        if (recoveryError instanceof NotFoundException) throw recoveryError;
        throw new ChatProblem(
          503,
          "CHAT_TITLE_UNAVAILABLE",
          "Conversation title is unavailable",
        );
      }
      if (completed) return this.replayRename(completed, fingerprint);
      if (
        error instanceof HttpException &&
        [404, 409, 412].includes(error.getStatus())
      )
        throw error;
      throw new ChatProblem(
        503,
        "CHAT_TITLE_UNAVAILABLE",
        "Conversation title is unavailable",
      );
    }
  }

  private replayRename(
    command: ChatCommand,
    fingerprint: string,
  ): RenameTitleResult {
    if (command.fingerprint !== fingerprint)
      throw new ChatProblem(
        409,
        "IDEMPOTENCY_KEY_REUSED",
        "Idempotency key was reused",
      );
    if (
      command.state === "SUCCEEDED" &&
      command.response &&
      "operation" in command.response
    ) {
      try {
        return this.crypto.decryptRenameResult(
          command.ownerAccountId,
          command.conversationId,
          command._id,
          command.response.encryptedResult,
        );
      } catch {
        throw new ChatProblem(
          503,
          "CHAT_TITLE_UNAVAILABLE",
          "Conversation title is unavailable",
        );
      }
    }
    throw new ChatProblem(
      503,
      "CHAT_TITLE_UNAVAILABLE",
      "Conversation title is unavailable",
    );
  }

  /** Notes on the owner's other recent Mầm conversations, newest first; any failure leaves a note out and never fails the turn. */
  private async previousConversations(
    owner: string,
    conversationId: string,
    command: ChatCommand,
    tokenBudget: number,
    sendDeadline: number,
  ): Promise<PreviousConversation[]> {
    const now = this.clock.now();
    let candidates: Conversation[];
    try {
      candidates = await this.repository.memoryCandidates(
        owner,
        conversationId,
        new Date(now.getTime() - 30 * 86_400_000),
        now,
        3,
      );
    } catch {
      this.logger.warn("CHAT_MEMORY_UNAVAILABLE");
      return [];
    }
    // Leave the reply at least 12 s of the send deadline.
    const generationMs = noteGenerationMs(sendDeadline, Date.now());
    const day = new Intl.DateTimeFormat("en-GB", {
      timeZone: this.configuration.CHAT_DEFAULT_TIMEZONE,
      day: "2-digit",
      month: "2-digit",
    });
    const notes = await Promise.all(
      candidates.map(async (conversation) => {
        try {
          const fresh =
            conversation.memoryNote !== undefined &&
            conversation.memoryNoteVersion === MAM_MEMORY_NOTE_VERSION &&
            conversation.memoryNoteUpdatedAt !== undefined &&
            conversation.memoryNoteUpdatedAt >= conversation.updatedAt;
          const note =
            fresh && conversation.memoryNote
              ? this.crypto.decryptMemoryNote(
                  owner,
                  conversation._id,
                  conversation.memoryNote,
                )
              : generationMs > 0
                ? await this.singleFlightNote(
                    owner,
                    conversation,
                    command,
                    tokenBudget,
                    generationMs,
                  )
                : null;
          return note
            ? {
                date: day.format(conversation.updatedAt),
                title: this.crypto.title(conversation).title,
                note,
              }
            : null;
        } catch {
          this.logger.warn("CHAT_MEMORY_NOTE_FAILED");
          return null;
        }
      }),
    );
    return notes.filter((note) => note !== null);
  }

  // shortcut: in-process only; two service instances can still both generate the same note (last write wins), fine at demo scale.
  private readonly notesInFlight = new Map<string, Promise<string | null>>();

  private singleFlightNote(
    owner: string,
    conversation: Conversation,
    command: ChatCommand,
    tokenBudget: number,
    timeoutMs: number,
  ): Promise<string | null> {
    const key = `${owner}:${conversation._id}:${conversation.updatedAt.toISOString()}`;
    const running = this.notesInFlight.get(key);
    if (running) return running;
    const note = this.writeMemoryNote(
      owner,
      conversation,
      command,
      tokenBudget,
      timeoutMs,
    ).finally(() => this.notesInFlight.delete(key));
    this.notesInFlight.set(key, note);
    return note;
  }

  /** One provider call on the cheaper FREE/PLUS route, charged to the owner's daily token budget. */
  private async writeMemoryNote(
    owner: string,
    conversation: Conversation,
    command: ChatCommand,
    tokenBudget: number,
    timeoutMs: number,
  ): Promise<string | null> {
    const transcript = conversationMemory(
      conversation.messages,
      emptySources(),
      (message) => this.crypto.decrypt(owner, conversation._id, message),
      MAM_NOTE_TRANSCRIPT_LIMITS,
    ).history;
    if (transcript.length === 0) return null;
    const message = JSON.stringify(transcript);
    const empty: MinimizedContext = { kinds: [], prompt: "" };
    const estimate = estimateInputTokens(
      mamMemoryNoteSystem,
      companionUserInput({ message, context: empty }),
    );
    await this.repository.reserveAttempt(command, estimate, tokenBudget);
    let usage: { input: number; output: number } | undefined;
    let reply: ProviderReply | undefined;
    const signal = AbortSignal.timeout(timeoutMs);
    try {
      reply = await Promise.race([
        this.provider.reply(
          message,
          empty,
          selectCompanionProviderRoute(this.configuration, "FREE"),
          {
            memoryNote: true,
            signal,
            onUsage: (input, output) => {
              usage = { input, output };
            },
          },
        ),
        new Promise<never>((_resolve, reject) => {
          const timeout = () => {
            reject(new ProviderFailure("RETRYABLE", "TIMEOUT"));
          };
          if (signal.aborted) timeout();
          else signal.addEventListener("abort", timeout, { once: true });
        }),
      ]);
    } finally {
      const actual = usage
        ? usage.input + usage.output
        : reply
          ? reply.inputTokens + reply.outputTokens
          : estimate;
      await this.repository.settleAttempt(command, actual - estimate);
    }
    const note = memoryNoteWithinLimit(reply.message.trim());
    if (
      !note ||
      linkOrMarkup.test(note) ||
      unsafeAssistantPatterns.some((pattern) => pattern.test(note))
    )
      return null;
    await this.repository.saveMemoryNote(
      owner,
      conversation._id,
      conversation.updatedAt,
      this.crypto.encryptMemoryNote(owner, conversation._id, note),
      MAM_MEMORY_NOTE_VERSION,
    );
    return note;
  }

  private async generate(
    request: ChatRequest,
    conversation: Conversation,
    message: string,
    opening: ConversationOpening | undefined,
    command: ChatCommand,
    decision: EntitlementDecision,
    tokenBudget: number,
    sendDeadline: number,
    requestTitle: boolean,
  ): Promise<GeneratedReply> {
    const { ownerAccountId: owner, conversationId } = command;
    const correlationId = request.id ?? randomUUID();
    let authorization = await this.consent.snapshot(
      bearer(request),
      correlationId,
    );
    if (!authorization.chat.authorized)
      throw new ChatProblem(
        403,
        "AI_CONSENT_REQUIRED",
        "AI processing consent is required",
      );
    let minimized: MinimizedContext = { kinds: [], prompt: "" };
    if (
      authorization.context.authorized &&
      hasPersonalSelection(conversation.context.sources)
    ) {
      try {
        minimized = await this.context.assemble(
          owner,
          bearer(request),
          correlationId,
          conversation.context.sources,
        );
      } catch (error) {
        authorization = await this.consent.snapshot(
          bearer(request),
          correlationId,
        );
        if (!authorization.chat.authorized)
          throw new ChatProblem(
            403,
            "AI_CONSENT_REQUIRED",
            "AI processing consent is required",
          );
        if (authorization.context.authorized) throw error;
      }
    }
    authorization = await this.consent.snapshot(bearer(request), correlationId);
    if (!authorization.chat.authorized)
      throw new ChatProblem(
        403,
        "AI_CONSENT_REQUIRED",
        "AI processing consent is required",
      );
    if (!authorization.context.authorized)
      minimized = { kinds: [], prompt: "" };
    const route = this.route(decision);
    const sources = authorization.context.authorized
      ? conversation.context.sources
      : emptySources();
    // Owner decision 2026-11-23: TEXT always runs Mầm v3 with its friend history, catalogue and suggestion.
    const memory = conversationMemory(
      conversation.messages,
      sources,
      (message) => this.crypto.decrypt(owner, conversationId, message),
      MAM_HISTORY_LIMITS,
    );
    let friend: FriendInput = {
      history: memory.history,
      catalog: await this.catalog.items(),
    };
    minimized = {
      ...minimized,
      kinds: [...new Set([...minimized.kinds, ...memory.kinds])],
    };
    const finalAuthorization = await this.consent.snapshot(
      bearer(request),
      correlationId,
    );
    if (!finalAuthorization.chat.authorized)
      throw new ChatProblem(
        403,
        "AI_CONSENT_REQUIRED",
        "AI processing consent is required",
      );
    if (!finalAuthorization.context.authorized) {
      minimized = { kinds: [], prompt: "" };
      friend = {
        ...friend,
        history: conversationMemory(
          conversation.messages,
          emptySources(),
          (message) => this.crypto.decrypt(owner, conversationId, message),
          MAM_HISTORY_LIMITS,
        ).history,
      };
    }
    const openingKind =
      opening === "FROM_JOURNAL"
        ? "JOURNAL"
        : opening === "FROM_RESULT"
          ? "REASSESSMENT"
          : null;
    const trustedOpeningInstruction = opening
      ? finalAuthorization.context.authorized &&
        openingKind !== null &&
        minimized.kinds.includes(openingKind)
        ? openingInstruction[opening]
        : plainOpeningInstruction
      : undefined;
    const assistantReplyNumber =
      conversation.messages.filter((message) => message.role === "ASSISTANT")
        .length + 1;
    // Count the arc on every recent message, not the byte-capped provider history; only the mode leaves the server.
    // A message that used personal context the owner no longer allows is counted but never decrypted (ADR 0050).
    const modeSources = finalAuthorization.context.authorized
      ? sources
      : emptySources();
    const selectedMode = opening
      ? "CLARIFY"
      : selectResponseMode(
          message,
          readableTurns(
            conversation.messages.slice(-8),
            modeSources,
            (message) => this.crypto.decrypt(owner, conversationId, message),
          ),
        );
    const pauseRequested =
      /^(?:thôi|để sau|không muốn nói nữa)(?:\s|[.!?]|$)/iu.test(message);
    const responseMode =
      selectedMode === "BOUNDARY"
        ? selectedMode
        : pauseRequested
          ? "LISTEN"
          : assistantReplyNumber < 3
            ? "CLARIFY"
            : selectedMode;
    const replyEstimate = () =>
      estimateInputTokens(
        companionGuidanceSystem({
          channel: "TEXT",
          friend: true,
          mamTextV3: true,
          responseMode,
          plan: decision.packageCode,
        }) +
          (requestTitle ? `\n${providerTitleInstruction}` : "") +
          (trustedOpeningInstruction ? `\n${trustedOpeningInstruction}` : ""),
        companionUserInput({
          message,
          context: minimized,
          friend,
          assistantReplyNumber,
        }),
      );
    // MB-846c: notes need effective L2 at the final check; without it they are purged.
    if (!finalAuthorization.context.authorized)
      await this.repository.purgeMemoryNotes(owner).catch(() => {
        this.logger.warn("CHAT_MEMORY_PURGE_FAILED");
      });
    else {
      // Notes reserve below what the reply itself may need, so they are skipped before the reply can hit 429.
      const replyHeadroom =
        replyEstimate() + companionMaxOutputTokens + MEMORY_BLOCK_TOKENS;
      const previousConversations = await this.previousConversations(
        owner,
        conversationId,
        command,
        tokenBudget - replyHeadroom,
        sendDeadline,
      );
      if (previousConversations.length > 0)
        friend = { ...friend, previousConversations };
    }
    const estimate = replyEstimate();
    const deadlineFailure = () =>
      new ChatProblem(
        503,
        "CHAT_PROVIDER_UNAVAILABLE",
        "AI provider is unavailable",
      );
    let reply: ProviderReply | undefined;
    let assistant: string | undefined;
    let firstFailure: ChatProblem | undefined;
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const remainingMs = sendDeadline - Date.now();
      if (attempt === 1 && remainingMs < 3_000)
        throw firstFailure ?? deadlineFailure();
      if (remainingMs <= 0) throw deadlineFailure();
      await this.repository.reserveAttempt(command, estimate, tokenBudget);
      const signal = AbortSignal.timeout(
        Math.min(providerAttemptMs(true), remainingMs),
      );
      let usage: { input: number; output: number } | undefined;
      let attemptedReply: ProviderReply | undefined;
      let attemptError: unknown;
      try {
        attemptedReply = await Promise.race([
          this.provider.reply(message, minimized, route, {
            friend,
            responseMode,
            assistantReplyNumber,
            ...(trustedOpeningInstruction
              ? { openingInstruction: trustedOpeningInstruction }
              : {}),
            ...(requestTitle ? { requestTitle: true } : {}),
            plan: decision.packageCode,
            signal,
            onUsage: (input, output) => {
              usage = { input, output };
            },
          }),
          new Promise<never>((_resolve, reject) => {
            const timeout = () => {
              reject(new ProviderFailure("RETRYABLE", "TIMEOUT"));
            };
            if (signal.aborted) timeout();
            else signal.addEventListener("abort", timeout, { once: true });
          }),
        ]);
        assistant = validatedAssistantMessage(attemptedReply.message, {
          rejectLinks: true,
          maxLength: MAM_TEXT_V3_MAX_CHARACTERS,
        });
      } catch (error) {
        attemptError = error;
      }
      const actual = usage
        ? usage.input + usage.output
        : attemptedReply
          ? attemptedReply.inputTokens + attemptedReply.outputTokens
          : estimate;
      const usedTokens = await this.repository.settleAttempt(
        command,
        actual - estimate,
      );
      if (usedTokens > tokenBudget)
        throw new ChatProblem(
          429,
          "CHAT_TOKEN_BUDGET_EXHAUSTED",
          "AI token budget is exhausted",
        );
      if (Date.now() >= sendDeadline) throw deadlineFailure();
      if (!attemptError && attemptedReply && assistant) {
        reply = attemptedReply;
        break;
      }
      const retryable =
        attemptError instanceof ProviderFailure
          ? attemptError.kind === "RETRYABLE"
          : attemptError instanceof ChatProblem
            ? attemptError.code === "CHAT_PROVIDER_INVALID_RESPONSE"
            : true;
      const terminalFailure =
        attemptError instanceof ChatProblem
          ? attemptError
          : new ChatProblem(
              503,
              "CHAT_PROVIDER_UNAVAILABLE",
              "AI provider is unavailable",
            );
      if (attempt === 1 || !retryable) throw terminalFailure;
      firstFailure = terminalFailure;
    }
    if (!reply || !assistant) throw deadlineFailure();
    return {
      assistant,
      contextKinds: minimized.kinds,
      route,
      suggestion: opening
        ? null
        : resolveSuggestion(reply.suggestion, friend.catalog),
      title: reply.title,
    };
  }

  private async withTitle(
    owner: string,
    result: SendResult,
  ): Promise<SendResult> {
    try {
      const conversation = await this.repository.findConversation(
        owner,
        result.conversationId,
      );
      return conversation
        ? { ...result, ...this.crypto.title(conversation) }
        : result;
    } catch {
      return result;
    }
  }

  private route(decision: EntitlementDecision): ChatRoute {
    return {
      workload: "COMPANION_CHAT",
      servicePlan: decision.packageCode,
      entitlementSource: decision.source,
      entitlementPolicyVersion: decision.policyVersion,
      entitlementVersion: decision.version,
      ...selectCompanionProviderRoute(this.configuration, decision.packageCode),
    };
  }

  private async replay(
    command: ChatCommand,
    fingerprint: string,
  ): Promise<SendResult> {
    if (command.fingerprint !== fingerprint)
      throw new ChatProblem(
        409,
        "IDEMPOTENCY_KEY_REUSED",
        "Idempotency key was reused",
      );
    if (
      command.state === "SUCCEEDED" &&
      command.response &&
      !("operation" in command.response)
    ) {
      // The snapshot never holds the suggestion; restore it from the encrypted assistant message.
      const { assistantMessageId } = command.response;
      let conversation: Conversation | null;
      try {
        conversation = await this.repository.findConversation(
          command.ownerAccountId,
          command.conversationId,
        );
      } catch {
        return { ...command.response, suggestion: null };
      }
      const message = conversation?.messages.find(
        (value) => value.messageId === assistantMessageId,
      );
      let title: Partial<Pick<RenameTitleResult, "title" | "titleVersion">> =
        {};
      try {
        if (conversation) title = this.crypto.title(conversation);
      } catch {
        title = {};
      }
      return {
        ...command.response,
        suggestion: message
          ? this.crypto.decryptSuggestion(
              command.ownerAccountId,
              command.conversationId,
              message,
            )
          : null,
        ...title,
      };
    }
    if (
      command.state === "RUNNING" &&
      command.createdAt.getTime() < this.clock.now().getTime() - abandonedSendMs
    ) {
      await this.repository.fail(
        command,
        "CHAT_PROVIDER_UNAVAILABLE",
        503,
        "AI provider is unavailable",
      );
      const settled = await this.repository.findCommand(
        command.ownerAccountId,
        command.keyHash,
      );
      if (settled && settled.state !== "RUNNING")
        return this.replay(settled, fingerprint);
    }
    if (command.state === "FAILED")
      throw new ChatProblem(
        command.failureStatus ?? 503,
        command.failureCode ?? "CHAT_REQUEST_FAILED",
        command.failureTitle ?? "Chat request failed",
      );
    throw new ChatProblem(
      409,
      "CHAT_REQUEST_IN_PROGRESS",
      "Chat request is in progress",
    );
  }

  private failure(error: unknown, code: string, title: string) {
    if (error instanceof ChatProblem)
      return {
        code: error.code,
        status: error.getStatus(),
        title: error.safeTitle,
      };
    if (error instanceof ConsentUnavailableError)
      return {
        code: "CONSENT_OR_ENTITLEMENT_UNAVAILABLE",
        status: 503,
        title: "Consent is unavailable",
      };
    if (error instanceof HttpException) {
      const response = error.getResponse();
      return {
        code:
          typeof response === "object" &&
          "code" in response &&
          typeof response.code === "string"
            ? response.code
            : code,
        status: error.getStatus(),
        title:
          typeof response === "object" &&
          "title" in response &&
          typeof response.title === "string"
            ? response.title
            : title,
      };
    }
    return { code, status: 503, title };
  }
}
