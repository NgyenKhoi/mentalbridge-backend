import { Injectable, InternalServerErrorException } from "@nestjs/common";
import { Binary } from "mongodb";
import {
  createCipheriv,
  createDecipheriv,
  createHmac,
  randomBytes,
} from "node:crypto";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type {
  EncryptedContent,
  JournalMood,
  Revision,
} from "./journal.types.js";
import { moodSchema } from "./journal.dto.js";

const binaryBuffer = (value: Buffer | Binary): Buffer =>
  Buffer.isBuffer(value) ? value : Buffer.from(value.buffer);

@Injectable()
export class JournalEncryption {
  constructor(private readonly configuration: Configuration) {}
  encrypt(
    ownerAccountId: string,
    entryId: string,
    revision: number,
    text: string,
  ): EncryptedContent {
    const iv = randomBytes(12);
    const encryptedAt = new Date();
    const cipher = createCipheriv(
      "aes-256-gcm",
      this.configuration.JOURNAL_ENCRYPTION_KEY,
      iv,
    );
    cipher.setAAD(
      Buffer.from(`${ownerAccountId}:${entryId}:${String(revision)}`),
    );
    const ciphertext = Buffer.concat([
      cipher.update(text, "utf8"),
      cipher.final(),
    ]);
    return {
      ciphertext,
      iv,
      tag: cipher.getAuthTag(),
      algorithm: "AES-256-GCM",
      keyId: this.configuration.JOURNAL_ENCRYPTION_KEY_ID,
      encryptedAt,
    };
  }
  decrypt(ownerAccountId: string, entryId: string, revision: Revision): string {
    try {
      const decipher = createDecipheriv(
        "aes-256-gcm",
        this.configuration.JOURNAL_ENCRYPTION_KEY,
        binaryBuffer(revision.content.iv),
      );
      decipher.setAAD(
        Buffer.from(
          `${ownerAccountId}:${entryId}:${String(revision.revision)}`,
        ),
      );
      decipher.setAuthTag(binaryBuffer(revision.content.tag));
      return Buffer.concat([
        decipher.update(binaryBuffer(revision.content.ciphertext)),
        decipher.final(),
      ]).toString("utf8");
    } catch {
      throw new InternalServerErrorException();
    }
  }
  encryptMood(
    ownerAccountId: string,
    entryId: string,
    revision: number,
    mood: JournalMood,
  ): EncryptedContent {
    const iv = randomBytes(12);
    const encryptedAt = new Date();
    const cipher = createCipheriv(
      "aes-256-gcm",
      this.configuration.JOURNAL_ENCRYPTION_KEY,
      iv,
    );
    cipher.setAAD(
      Buffer.from(`${ownerAccountId}:${entryId}:${String(revision)}:mood`),
    );
    const ciphertext = Buffer.concat([
      cipher.update(mood, "utf8"),
      cipher.final(),
    ]);
    return {
      ciphertext,
      iv,
      tag: cipher.getAuthTag(),
      algorithm: "AES-256-GCM",
      keyId: this.configuration.JOURNAL_ENCRYPTION_KEY_ID,
      encryptedAt,
    };
  }
  decryptMood(
    ownerAccountId: string,
    entryId: string,
    revision: Revision,
  ): JournalMood | null {
    if (!revision.mood) return null;
    try {
      const decipher = createDecipheriv(
        "aes-256-gcm",
        this.configuration.JOURNAL_ENCRYPTION_KEY,
        binaryBuffer(revision.mood.iv),
      );
      decipher.setAAD(
        Buffer.from(
          `${ownerAccountId}:${entryId}:${String(revision.revision)}:mood`,
        ),
      );
      decipher.setAuthTag(binaryBuffer(revision.mood.tag));
      return moodSchema.parse(
        Buffer.concat([
          decipher.update(binaryBuffer(revision.mood.ciphertext)),
          decipher.final(),
        ]).toString("utf8"),
      );
    } catch {
      throw new InternalServerErrorException();
    }
  }
  keyHash(key: string): string {
    return createHmac("sha256", this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY)
      .update(key)
      .digest("base64url");
  }
  fingerprint(value: unknown): string {
    return createHmac("sha256", this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY)
      .update(JSON.stringify(value))
      .digest("base64url");
  }
  contentHash(text: string): string {
    return createHmac("sha256", this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY)
      .update(text)
      .digest("base64");
  }
}
