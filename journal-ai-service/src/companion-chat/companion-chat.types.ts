import { HttpException } from "@nestjs/common";
import { Binary } from "mongodb";
import type { VoiceObserver } from "../llm-providers/voice-diagnostics.js";
import type {
  CompanionSuggestion,
  ProviderSuggestion,
} from "./companion-suggestion.js";
import type { FriendInput } from "./companion-text-request.js";
import type { ResponseMode } from "./companion-response-mode.js";
import { ResourceCatalog } from "./resource-catalog.js";
import type { ConsentClient } from "../analysis/ai-consent.js";
import type {
  AiProviderId,
  EntitlementClient,
  EntitlementDecision,
  ServicePlan,
} from "../model-routing/model-routing.js";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";

export const REPOSITORY = "COMPANION_CHAT_REPOSITORY";

export const CONSENT = "COMPANION_CHAT_CONSENT";

export const ENTITLEMENT = "COMPANION_CHAT_ENTITLEMENT";

export const CONTEXT = "COMPANION_CHAT_CONTEXT";

export const PROVIDER = "COMPANION_CHAT_PROVIDER";

export const CLOCK = "COMPANION_CHAT_CLOCK";

export interface ChatRequest extends AuthenticatedRequest {
  readonly id?: string;
  readonly body: unknown;
}

export interface EncryptedChatText {
  ciphertext: Buffer | Binary;
  iv: Buffer | Binary;
  tag: Buffer | Binary;
  algorithm: "AES-256-GCM";
  keyId: string;
}

export interface ChatRoute {
  workload: "COMPANION_CHAT";
  servicePlan: ServicePlan;
  entitlementSource: EntitlementDecision["source"];
  entitlementPolicyVersion: string;
  entitlementVersion: number;
  routingPolicyVersion: string;
  providerApprovalVersion: string;
  provider: AiProviderId;
  model: string;
  promptVersion: "companion-chat-v1";
}

export interface ChatMessage {
  messageId: string;
  role: "USER" | "ASSISTANT";
  content: EncryptedChatText;
  createdAt: Date;
  route: ChatRoute | null;
  contextKinds: ContextKind[];
  suggestion?: EncryptedChatText;
  channel?: "VOICE";
  voiceSessionId?: string;
  safetyReply?: true;
}

export type ContextKind =
  "JOURNAL" | "SUPPORT_PLAN" | "REASSESSMENT" | "RESOURCE";

export interface ConversationContextSources {
  plan: boolean;
  diary: boolean;
  screening: boolean;
  resourceIds: string[];
}

export interface ConversationContext {
  sources: ConversationContextSources;
  updatedAt: Date;
}

export interface Conversation {
  _id: string;
  ownerAccountId: string;
  title: string;
  encryptedTitle?: EncryptedChatText;
  context: ConversationContext;
  messages: ChatMessage[];
  createdAt: Date;
  updatedAt: Date;
  expiresAt: Date;
  /** MB-846c: encrypted third-person note on this conversation, read by later Mầm conversations only with effective L2. */
  memoryNote?: EncryptedChatText;
  /** The conversation updatedAt the note summarises; a later updatedAt makes it stale. */
  memoryNoteUpdatedAt?: Date;
  memoryNoteVersion?: string;
}

export type ConversationSummary = Omit<Conversation, "messages">;

export interface QuotaSnapshot {
  plan: ServicePlan;
  policyVersion: "companion-quota-v2";
  remaining: number | null;
  resetAt: string;
  limitDisplayed: boolean;
}

export interface SendResult {
  conversationId: string;
  userMessageId: string;
  assistantMessageId: string;
  assistant: string;
  createdAt: string;
  contextKinds: ContextKind[];
  quota: QuotaSnapshot;
  suggestion: CompanionSuggestion | null;
  safetyReply?: true;
  title?: string;
  titleVersion?: string;
}

export interface RenameTitleResult {
  conversationId: string;
  title: string;
  titleVersion: string;
}

export interface RenameTitleOutcome {
  operation: "RENAME_TITLE";
  encryptedResult: EncryptedChatText;
}

export interface ChatCommand {
  _id: string;
  ownerAccountId: string;
  conversationId: string;
  keyHash: string;
  fingerprint: string;
  state: "RUNNING" | "SUCCEEDED" | "FAILED";
  response: SendResult | RenameTitleOutcome | null;
  failureCode: string | null;
  failureStatus: number | null;
  failureTitle: string | null;
  createdAt: Date;
  updatedAt: Date;
  expiresAt: Date;
}

export interface ContextSelection {
  plan: boolean;
  diary: boolean;
  screening: boolean;
  resourceIds: string[];
}

export interface MinimizedContext {
  kinds: ContextKind[];
  prompt: string;
}

export interface ProviderReply {
  message: string;
  expression?: "neutral" | "comfort";
  inputTokens: number;
  outputTokens: number;
  usageSource?: "PROVIDER" | "ESTIMATED";
  suggestion?: ProviderSuggestion | null;
  title?: string;
}

export interface GeneratedReply {
  assistant: string;
  contextKinds: ContextKind[];
  route: ChatRoute | null;
  suggestion: CompanionSuggestion | null;
  title?: string | undefined;
}

export interface ProviderSpeechUnit {
  message: string;
  expression: "neutral" | "comfort";
}

export interface ChatProvider {
  reply(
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
      /** MB-846c: userMessage is an earlier conversation; return its memory note as message. */
      memoryNote?: boolean;
      onUsage?: (inputTokens: number, outputTokens: number) => void;
    },
  ): Promise<ProviderReply>;
}

export interface ChatContextAssembler {
  assemble(
    ownerAccountId: string,
    bearer: string,
    correlationId: string,
    selection: ContextSelection,
  ): Promise<MinimizedContext>;
}

export interface CompanionClock {
  now(): Date;
}

export interface ChatRepository {
  createConversation(conversation: Conversation): Promise<Conversation>;
  listConversations(ownerAccountId: string): Promise<ConversationSummary[]>;
  findConversation(
    ownerAccountId: string,
    conversationId: string,
  ): Promise<Conversation | null>;
  updateConversationContext(
    ownerAccountId: string,
    conversationId: string,
    context: ConversationContext,
  ): Promise<Conversation | null>;
  deleteConversation(
    ownerAccountId: string,
    conversationId: string,
  ): Promise<boolean>;
  /** Up to limit other unexpired conversations updated since, newest first, with their last 20 messages. */
  memoryCandidates(
    ownerAccountId: string,
    excludeConversationId: string,
    since: Date,
    now: Date,
    limit: number,
  ): Promise<Conversation[]>;
  /** Stores a note for the conversation state it summarised; a newer conversation keeps its old note. */
  saveMemoryNote(
    ownerAccountId: string,
    conversationId: string,
    summarisedUpdatedAt: Date,
    note: EncryptedChatText,
    version: string,
  ): Promise<void>;
  purgeMemoryNotes(ownerAccountId: string): Promise<void>;
  findCommand(
    ownerAccountId: string,
    keyHash: string,
  ): Promise<ChatCommand | null>;
  beginCommand(command: ChatCommand): Promise<void>;
  reserve(
    ownerAccountId: string,
    reservationId: string,
    localDate: string,
    minuteBucket: string,
    plan: ServicePlan,
    answerLimit: number,
    rateLimit: number,
    tokenBudget: number,
    expiresAt: Date,
    abandonedBefore: Date,
  ): Promise<{ successfulAnswers: number; usedTokens: number }>;
  reserveAttempt(
    command: ChatCommand,
    estimate: number,
    budget: number,
  ): Promise<void>;
  settleAttempt(command: ChatCommand, difference: number): Promise<number>;
  complete(
    command: ChatCommand,
    userMessage: ChatMessage | null,
    assistantMessage: ChatMessage,
    result: SendResult,
    deadline: number,
    encryptedTitle?: EncryptedChatText,
  ): Promise<void>;
  renameTitle(
    command: ChatCommand,
    expected: Conversation,
    encryptedTitle: EncryptedChatText,
  ): Promise<void>;
  fail(
    command: ChatCommand,
    code: string,
    status: number,
    title: string,
  ): Promise<void>;
}

export interface CompanionChatDependencies {
  repository?: ChatRepository;
  consentClient?: ConsentClient;
  entitlementClient?: EntitlementClient;
  contextAssembler?: ChatContextAssembler;
  provider?: ChatProvider;
  clock?: CompanionClock;
  catalog?: Pick<ResourceCatalog, "items">;
}

export class ChatProblem extends HttpException {
  constructor(
    status: number,
    readonly code: string,
    readonly safeTitle: string,
  ) {
    super({ statusCode: status, status, code, title: safeTitle }, status);
  }
}
