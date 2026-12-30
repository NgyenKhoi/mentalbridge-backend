import { Injectable, Logger } from "@nestjs/common";
import { Binary } from "mongodb";
import {
  createCipheriv,
  createDecipheriv,
  createHmac,
  randomBytes,
} from "node:crypto";
import { z } from "zod";
import {
  SUGGESTION_DESTINATIONS,
  type CompanionSuggestion,
} from "./companion-suggestion.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type {
  ChatMessage,
  ConversationSummary,
  EncryptedChatText,
  RenameTitleResult,
} from "./companion-chat.types.js";
import {
  conversationTitleSchema,
  defaultConversationTitle,
  renameTitleResultSchema,
  uuid,
} from "./companion-chat.dto.js";

export const buffer = (value: Buffer | Binary): Buffer =>
  Buffer.isBuffer(value) ? value : Buffer.from(value.buffer);

export const digest = (key: Buffer, value: string): string =>
  createHmac("sha256", key).update(value).digest("base64url");

@Injectable()
export class ChatCrypto {
  private readonly logger = new Logger(ChatCrypto.name);

  constructor(private readonly configuration: ServiceConfiguration) {}

  encryptTitle(owner: string, conversationId: string, title: string) {
    return this.seal(`${owner}:${conversationId}:title`, title);
  }

  decryptTitle(
    owner: string,
    conversationId: string,
    envelope: EncryptedChatText | undefined,
  ) {
    if (!envelope) throw new Error("Title encryption metadata is unavailable");
    z.object({
      algorithm: z.literal("AES-256-GCM"),
      keyId: z.literal(this.configuration.JOURNAL_ENCRYPTION_KEY_ID),
    }).parse(envelope);
    const title = this.open(`${owner}:${conversationId}:title`, envelope);
    if (Array.from(title).length > 80)
      throw new Error("Title bounds are invalid");
    conversationTitleSchema.parse(title);
    return title;
  }

  titleVersion(conversation: ConversationSummary): string {
    const bytes = (value: unknown): unknown =>
      Buffer.isBuffer(value) || value instanceof Binary
        ? buffer(value).toString("base64")
        : value;
    const envelope = conversation.encryptedTitle;
    const state = Object.hasOwn(conversation, "encryptedTitle")
      ? [
          "encrypted",
          envelope
            ? [
                envelope.algorithm,
                envelope.keyId,
                bytes(envelope.iv),
                bytes(envelope.tag),
                bytes(envelope.ciphertext),
              ]
            : envelope,
        ]
      : ["legacy", conversation.title];
    return digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      JSON.stringify([conversation.ownerAccountId, conversation._id, state]),
    );
  }

  title(
    conversation: ConversationSummary,
  ): Pick<RenameTitleResult, "title" | "titleVersion"> {
    let title = conversation.title;
    if (Object.hasOwn(conversation, "encryptedTitle")) {
      try {
        title = this.decryptTitle(
          conversation.ownerAccountId,
          conversation._id,
          conversation.encryptedTitle,
        );
      } catch {
        this.logger.warn("CHAT_TITLE_DECRYPT_FAILED");
        title = defaultConversationTitle;
      }
    }
    return { title, titleVersion: this.titleVersion(conversation) };
  }

  encryptRenameResult(
    owner: string,
    conversationId: string,
    commandId: string,
    result: RenameTitleResult,
  ) {
    return this.seal(
      `${owner}:${conversationId}:${commandId}:rename-title-result`,
      JSON.stringify(result),
    );
  }

  decryptRenameResult(
    owner: string,
    conversationId: string,
    commandId: string,
    envelope: EncryptedChatText,
  ): RenameTitleResult {
    return renameTitleResultSchema.parse(
      JSON.parse(
        this.open(
          `${owner}:${conversationId}:${commandId}:rename-title-result`,
          envelope,
        ),
      ),
    );
  }

  // A distinct AAD keeps a memory note from passing as a title or message.
  encryptMemoryNote(owner: string, conversationId: string, note: string) {
    return this.seal(`${owner}:${conversationId}:memory-note`, note);
  }

  decryptMemoryNote(
    owner: string,
    conversationId: string,
    envelope: EncryptedChatText,
  ): string {
    return this.open(`${owner}:${conversationId}:memory-note`, envelope);
  }

  encrypt(
    owner: string,
    conversationId: string,
    messageId: string,
    text: string,
  ) {
    return this.seal(`${owner}:${conversationId}:${messageId}`, text);
  }

  decrypt(owner: string, conversationId: string, message: ChatMessage): string {
    return this.open(
      `${owner}:${conversationId}:${message.messageId}`,
      message.content,
    );
  }

  // A distinct AAD keeps a suggestion envelope from passing as message content.
  encryptSuggestion(
    owner: string,
    conversationId: string,
    messageId: string,
    suggestion: CompanionSuggestion,
  ) {
    return this.seal(
      `${owner}:${conversationId}:${messageId}:suggestion`,
      JSON.stringify(suggestion),
    );
  }

  decryptSuggestion(
    owner: string,
    conversationId: string,
    message: ChatMessage,
  ): CompanionSuggestion | null {
    if (!message.suggestion) return null;
    // Optional: an unreadable suggestion drops the button, never the conversation.
    try {
      const text = this.open(
        `${owner}:${conversationId}:${message.messageId}:suggestion`,
        message.suggestion,
      );
      return storedSuggestionSchema.safeParse(JSON.parse(text)).data ?? null;
    } catch {
      return null;
    }
  }

  private seal(aad: string, text: string): EncryptedChatText {
    const iv = randomBytes(12);
    const cipher = createCipheriv(
      "aes-256-gcm",
      this.configuration.JOURNAL_ENCRYPTION_KEY,
      iv,
    );
    cipher.setAAD(Buffer.from(aad));
    const ciphertext = Buffer.concat([
      cipher.update(text, "utf8"),
      cipher.final(),
    ]);
    return {
      ciphertext,
      iv,
      tag: cipher.getAuthTag(),
      algorithm: "AES-256-GCM" as const,
      keyId: this.configuration.JOURNAL_ENCRYPTION_KEY_ID,
    };
  }

  private open(aad: string, envelope: EncryptedChatText): string {
    const decipher = createDecipheriv(
      "aes-256-gcm",
      this.configuration.JOURNAL_ENCRYPTION_KEY,
      buffer(envelope.iv),
    );
    decipher.setAAD(Buffer.from(aad));
    decipher.setAuthTag(buffer(envelope.tag));
    return Buffer.concat([
      decipher.update(buffer(envelope.ciphertext)),
      decipher.final(),
    ]).toString("utf8");
  }
}

const storedSuggestionSchema = z
  .object({
    destination: z.enum(SUGGESTION_DESTINATIONS),
    resourceId: uuid.nullable(),
    resourceTitle: z.string().min(1).max(200).nullable(),
  })
  .strict();
