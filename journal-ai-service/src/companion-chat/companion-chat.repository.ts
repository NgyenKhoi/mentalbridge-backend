import {
  ConflictException,
  Injectable,
  NotFoundException,
  type OnApplicationShutdown,
} from "@nestjs/common";
import { MongoClient, MongoServerError, type Collection } from "mongodb";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type { ServicePlan } from "../model-routing/model-routing.js";
import {
  type ChatCommand,
  type ChatMessage,
  ChatProblem,
  type ChatRepository,
  type Conversation,
  type ConversationContext,
  type ConversationSummary,
  type EncryptedChatText,
  type SendResult,
} from "./companion-chat.types.js";
import { defaultConversationTitle } from "./companion-chat.dto.js";

interface QuotaLedger {
  _id: string;
  ownerAccountId: string;
  localDate: string;
  plan: ServicePlan;
  successfulAnswers: number;
  usedTokens: number;
  reservations: string[];
  expiresAt: Date;
}

interface RateLedger {
  _id: string;
  ownerAccountId: string;
  minuteBucket: string;
  count: number;
  expiresAt: Date;
}

@Injectable()
export class MongoChatRepository
  implements ChatRepository, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly conversations: Collection<Conversation>;
  private readonly commands: Collection<ChatCommand>;
  private readonly quotas: Collection<QuotaLedger>;
  private readonly rates: Collection<RateLedger>;

  constructor(private readonly configuration: ServiceConfiguration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const db = this.client.db(configuration.MONGODB_DATABASE);
    this.conversations = db.collection("ai_companion_conversations");
    this.commands = db.collection("ai_companion_commands");
    this.quotas = db.collection("ai_companion_quota_ledgers");
    this.rates = db.collection("ai_companion_rate_ledgers");
  }

  private connect() {
    return this.client.connect().then(() => undefined);
  }

  async onApplicationShutdown() {
    await this.client.close();
  }

  async createConversation(value: Conversation) {
    await this.connect();
    await this.conversations.insertOne(value);
    return value;
  }

  async listConversations(ownerAccountId: string) {
    await this.connect();
    return this.conversations
      .aggregate<ConversationSummary>([
        { $match: { ownerAccountId } },
        { $sort: { updatedAt: -1, _id: -1 } },
        { $limit: 50 },
        {
          $project: {
            _id: 1,
            ownerAccountId: 1,
            title: 1,
            encryptedTitle: 1,
            context: 1,
            createdAt: 1,
            updatedAt: 1,
            expiresAt: 1,
          },
        },
      ])
      .toArray();
  }

  async findConversation(ownerAccountId: string, conversationId: string) {
    await this.connect();
    return this.conversations.findOne({ _id: conversationId, ownerAccountId });
  }

  async updateConversationContext(
    ownerAccountId: string,
    conversationId: string,
    context: ConversationContext,
  ) {
    await this.connect();
    return this.conversations.findOneAndUpdate(
      { _id: conversationId, ownerAccountId },
      { $set: { context, updatedAt: context.updatedAt } },
      { returnDocument: "after" },
    );
  }

  async deleteConversation(ownerAccountId: string, conversationId: string) {
    await this.connect();
    const session = this.client.startSession();
    try {
      let deleted = false;
      await session.withTransaction(async () => {
        const result = await this.conversations.deleteOne(
          { _id: conversationId, ownerAccountId },
          { session },
        );
        deleted = result.deletedCount === 1;
        if (deleted)
          await this.commands.deleteMany(
            { ownerAccountId, conversationId },
            { session },
          );
      });
      return deleted;
    } finally {
      await session.endSession();
    }
  }

  async memoryCandidates(
    ownerAccountId: string,
    excludeConversationId: string,
    since: Date,
    now: Date,
    limit: number,
  ) {
    await this.connect();
    return this.conversations
      .find(
        {
          ownerAccountId,
          _id: { $ne: excludeConversationId },
          "messages.1": { $exists: true },
          updatedAt: { $gte: since },
          expiresAt: { $gt: now },
        },
        { projection: { messages: { $slice: -20 } } },
      )
      .sort({ updatedAt: -1, _id: -1 })
      .limit(limit)
      .toArray();
  }

  async saveMemoryNote(
    ownerAccountId: string,
    conversationId: string,
    summarisedUpdatedAt: Date,
    note: EncryptedChatText,
    version: string,
  ) {
    await this.connect();
    await this.conversations.updateOne(
      { _id: conversationId, ownerAccountId, updatedAt: summarisedUpdatedAt },
      {
        $set: {
          memoryNote: note,
          memoryNoteUpdatedAt: summarisedUpdatedAt,
          memoryNoteVersion: version,
        },
      },
    );
  }

  async purgeMemoryNotes(ownerAccountId: string) {
    await this.connect();
    await this.conversations.updateMany(
      { ownerAccountId, memoryNote: { $exists: true } },
      {
        $unset: {
          memoryNote: "",
          memoryNoteUpdatedAt: "",
          memoryNoteVersion: "",
        },
      },
    );
  }

  async findCommand(ownerAccountId: string, keyHash: string) {
    await this.connect();
    return this.commands.findOne({ ownerAccountId, keyHash });
  }

  async beginCommand(command: ChatCommand) {
    await this.connect();
    try {
      await this.commands.insertOne(command);
    } catch (error) {
      throw new ConflictException({ cause: error });
    }
  }

  async reserve(
    ownerAccountId: string,
    reservationId: string,
    day: string,
    minuteBucket: string,
    plan: ServicePlan,
    answerLimit: number,
    rateLimit: number,
    tokenBudget: number,
    expiresAt: Date,
    abandonedBefore: Date,
  ) {
    await this.connect();
    const rateId = `${ownerAccountId}:${minuteBucket}`;
    const take = () =>
      this.rates.findOneAndUpdate(
        { _id: rateId, count: { $lt: rateLimit } },
        {
          $setOnInsert: { ownerAccountId, minuteBucket, expiresAt },
          $inc: { count: 1 },
        },
        { upsert: true, returnDocument: "after" },
      );
    const isDuplicateKey = (error: unknown) =>
      error instanceof MongoServerError && error.code === 11_000;
    try {
      // A concurrent first request may insert the bucket first; retry once against it.
      // A full bucket fails the filter again, so the retry still ends in a duplicate key.
      const rate = await take().catch((error: unknown) => {
        if (isDuplicateKey(error)) return take();
        throw error;
      });
      if (!rate) throw new Error("Chat rate ledger returned no bucket");
    } catch (error) {
      if (!isDuplicateKey(error)) throw error;
      throw new ChatProblem(429, "CHAT_RATE_LIMITED", "Too many chat requests");
    }

    const quotaId = `${ownerAccountId}:${day}`;
    try {
      try {
        const initial: QuotaLedger = {
          _id: quotaId,
          ownerAccountId,
          localDate: day,
          plan,
          successfulAnswers: 0,
          usedTokens: 0,
          reservations: [reservationId],
          expiresAt,
        };
        await this.quotas.insertOne(initial);
        return { successfulAnswers: 0, usedTokens: 0 };
      } catch (error) {
        // The owner/day ledger already exists; continue with the atomic limit guard.
        if (!isDuplicateKey(error)) throw error;
      }
      const takeAnswer = () =>
        this.quotas.findOneAndUpdate(
          {
            _id: quotaId,
            usedTokens: { $lt: tokenBudget },
            $expr: {
              $lt: [
                { $add: ["$successfulAnswers", { $size: "$reservations" }] },
                answerLimit,
              ],
            },
            reservations: { $ne: reservationId },
          },
          {
            $setOnInsert: {
              ownerAccountId,
              localDate: day,
              successfulAnswers: 0,
              usedTokens: 0,
              expiresAt,
            },
            $set: { plan },
            $addToSet: { reservations: reservationId },
          },
          { returnDocument: "after" },
        );
      const quota =
        (await takeAnswer()) ??
        ((await this.releaseAbandoned(quotaId, abandonedBefore))
          ? await takeAnswer()
          : null);
      if (!quota) {
        const current = await this.quotas.findOne(
          { _id: quotaId },
          { projection: { usedTokens: 1 } },
        );
        if (current && current.usedTokens >= tokenBudget)
          throw new ChatProblem(
            429,
            "CHAT_TOKEN_BUDGET_EXHAUSTED",
            "AI token budget is exhausted",
          );
        throw new ChatProblem(
          429,
          "CHAT_QUOTA_EXHAUSTED",
          "The AI Companion quota is exhausted",
        );
      }
      return {
        successfulAnswers: quota.successfulAnswers,
        usedTokens: quota.usedTokens,
      };
    } catch (error) {
      // The original fault matters more than a lost decrement on a one-minute bucket.
      await this.rates
        .updateOne({ _id: rateId }, { $inc: { count: -1 } })
        .catch(() => undefined);
      throw error;
    }
  }

  // complete() needs the reservation, so a send that wakes up after this cannot charge an answer.
  private async releaseAbandoned(quotaId: string, abandonedBefore: Date) {
    const ledger = await this.quotas.findOne(
      { _id: quotaId },
      { projection: { reservations: 1 } },
    );
    const reserved = ledger?.reservations ?? [];
    if (reserved.length === 0) return false;
    const live = await this.commands
      .find(
        {
          _id: { $in: reserved },
          state: "RUNNING",
          createdAt: { $gte: abandonedBefore },
        },
        { projection: { _id: 1 } },
      )
      .map((command) => command._id)
      .toArray();
    const released = await this.quotas.updateOne(
      { _id: quotaId },
      {
        $pull: {
          reservations: {
            $in: reserved.filter((id) => !live.includes(id)),
          },
        },
      },
    );
    return released.modifiedCount === 1;
  }

  async complete(
    command: ChatCommand,
    userMessage: ChatMessage | null,
    assistantMessage: ChatMessage,
    result: SendResult,
    deadline: number,
    encryptedTitle?: EncryptedChatText,
  ) {
    await this.connect();
    const session = this.client.startSession();
    try {
      await session.withTransaction(async () => {
        if (Date.now() >= deadline)
          throw new ChatProblem(
            503,
            "CHAT_PROVIDER_UNAVAILABLE",
            "AI provider is unavailable",
          );
        if (encryptedTitle)
          await this.conversations.updateOne(
            {
              _id: command.conversationId,
              ownerAccountId: command.ownerAccountId,
              $or: [
                { messages: { $size: 0 } },
                {
                  messages: { $size: 1 },
                  "messages.0.role": "ASSISTANT",
                },
              ],
              encryptedTitle: { $exists: false },
              title: defaultConversationTitle,
            },
            { $set: { encryptedTitle, title: defaultConversationTitle } },
            { session },
          );
        const conversation = await this.conversations.updateOne(
          {
            _id: command.conversationId,
            ownerAccountId: command.ownerAccountId,
            "messages.messageId": { $ne: assistantMessage.messageId },
            $expr: { $lte: [{ $size: "$messages" }, userMessage ? 398 : 399] },
          },
          {
            $push: {
              messages: {
                $each: userMessage
                  ? [userMessage, assistantMessage]
                  : [assistantMessage],
              },
            },
            $set: { updatedAt: new Date(result.createdAt) },
          },
          { session },
        );
        if (conversation.modifiedCount !== 1)
          throw new ChatProblem(
            409,
            "CHAT_CONVERSATION_LIMIT_REACHED",
            "Start a new conversation to continue",
          );
        const quota = await this.quotas.updateOne(
          {
            ownerAccountId: command.ownerAccountId,
            reservations: command._id,
          },
          {
            $pull: { reservations: command._id },
            $inc: { successfulAnswers: 1 },
          },
          { session },
        );
        // The filter has no limit, so no match means the reservation was released as abandoned.
        if (quota.modifiedCount !== 1)
          throw new ChatProblem(
            503,
            "CHAT_PROVIDER_UNAVAILABLE",
            "AI provider is unavailable",
          );
        const completed = await this.commands.updateOne(
          { _id: command._id, state: "RUNNING" },
          {
            $set: {
              state: "SUCCEEDED",
              response: result,
              updatedAt: new Date(result.createdAt),
            },
          },
          { session },
        );
        if (completed.modifiedCount !== 1)
          throw new Error("Atomic chat completion precondition failed");
        if (Date.now() >= deadline)
          throw new ChatProblem(
            503,
            "CHAT_PROVIDER_UNAVAILABLE",
            "AI provider is unavailable",
          );
      });
    } finally {
      await session.endSession();
    }
  }

  async reserveAttempt(command: ChatCommand, estimate: number, budget: number) {
    await this.connect();
    const charged = await this.quotas.updateOne(
      {
        ownerAccountId: command.ownerAccountId,
        reservations: command._id,
        usedTokens: { $lte: budget - estimate },
      },
      { $inc: { usedTokens: estimate } },
    );
    if (charged.modifiedCount !== 1)
      throw new ChatProblem(
        429,
        "CHAT_TOKEN_BUDGET_EXHAUSTED",
        "AI token budget is exhausted",
      );
  }

  async settleAttempt(command: ChatCommand, difference: number) {
    if (difference === 0) return 0;
    await this.connect();
    const charged = await this.quotas.findOneAndUpdate(
      { ownerAccountId: command.ownerAccountId, reservations: command._id },
      { $inc: { usedTokens: difference } },
      { returnDocument: "after" },
    );
    if (!charged) throw new Error("Chat attempt settlement failed");
    return charged.usedTokens;
  }

  async renameTitle(
    command: ChatCommand,
    expected: Conversation,
    encryptedTitle: EncryptedChatText,
  ) {
    await this.connect();
    const expectedTitle = expected.encryptedTitle;
    const session = this.client.startSession();
    try {
      await session.withTransaction(async () => {
        const updated = await this.conversations.updateOne(
          {
            _id: command.conversationId,
            ownerAccountId: command.ownerAccountId,
            expiresAt: { $gt: command.updatedAt },
            ...(Object.hasOwn(expected, "encryptedTitle") &&
            expectedTitle !== undefined
              ? {
                  encryptedTitle: {
                    $exists: true,
                    $eq: expectedTitle,
                  },
                }
              : { encryptedTitle: { $exists: false }, title: expected.title }),
          },
          {
            $set: {
              encryptedTitle,
              title: defaultConversationTitle,
              updatedAt: command.updatedAt,
            },
          },
          { session },
        );
        if (updated.matchedCount !== 1) {
          const live = await this.conversations.findOne(
            {
              _id: command.conversationId,
              ownerAccountId: command.ownerAccountId,
              expiresAt: { $gt: command.updatedAt },
            },
            { session, projection: { _id: 1 } },
          );
          if (!live) throw new NotFoundException();
          throw new ChatProblem(
            412,
            "CHAT_TITLE_VERSION_CONFLICT",
            "Conversation title has changed",
          );
        }
        await this.commands.insertOne(command, { session });
      });
    } finally {
      await session.endSession();
    }
  }

  async fail(
    command: ChatCommand,
    code: string,
    status: number,
    title: string,
  ) {
    await this.connect();
    await this.commands.updateOne(
      { _id: command._id, state: "RUNNING" },
      {
        $set: {
          state: "FAILED",
          failureCode: code,
          failureStatus: status,
          failureTitle: title,
          updatedAt: new Date(),
        },
      },
    );
    // Last, and unconditional: complete() already took its own, and a deleted command must not keep one.
    await this.quotas.updateOne(
      { ownerAccountId: command.ownerAccountId, reservations: command._id },
      { $pull: { reservations: command._id } },
    );
  }
}
