import { Injectable, ServiceUnavailableException } from "@nestjs/common";
import { Binary } from "mongodb";
import {
  createCipheriv,
  createDecipheriv,
  createHmac,
  randomBytes,
} from "node:crypto";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type {
  CheckInRevision,
  CheckInValue,
  EncryptedCheckInPayload,
} from "./emotion-check-in.types.js";
import { valueSchema } from "./emotion-check-in.dto.js";

const buffer = (value: Buffer | Binary): Buffer =>
  Buffer.isBuffer(value) ? value : Buffer.from(value.buffer);

@Injectable()
export class EmotionCheckInCrypto {
  constructor(private readonly configuration: Configuration) {}

  encrypt(
    ownerAccountId: string,
    localDate: string,
    revision: number,
    value: CheckInValue,
  ): EncryptedCheckInPayload {
    const iv = randomBytes(12);
    const encryptedAt = new Date();
    const cipher = createCipheriv(
      "aes-256-gcm",
      this.configuration.JOURNAL_ENCRYPTION_KEY,
      iv,
    );
    cipher.setAAD(
      Buffer.from(
        `${ownerAccountId}:${localDate}:${String(revision)}:emotion-check-in`,
      ),
    );
    const ciphertext = Buffer.concat([
      cipher.update(JSON.stringify(value), "utf8"),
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

  decrypt(
    ownerAccountId: string,
    localDate: string,
    revision: CheckInRevision,
  ): CheckInValue {
    try {
      const decipher = createDecipheriv(
        "aes-256-gcm",
        this.configuration.JOURNAL_ENCRYPTION_KEY,
        buffer(revision.payload.iv),
      );
      decipher.setAAD(
        Buffer.from(
          `${ownerAccountId}:${localDate}:${String(revision.revision)}:emotion-check-in`,
        ),
      );
      decipher.setAuthTag(buffer(revision.payload.tag));
      return valueSchema.parse(
        JSON.parse(
          Buffer.concat([
            decipher.update(buffer(revision.payload.ciphertext)),
            decipher.final(),
          ]).toString("utf8"),
        ),
      );
    } catch (error) {
      throw new ServiceUnavailableException({ cause: error });
    }
  }

  keyHash(value: string): string {
    return createHmac("sha256", this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY)
      .update(value)
      .digest("base64url");
  }

  fingerprint(value: unknown): string {
    return createHmac("sha256", this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY)
      .update(JSON.stringify(value))
      .digest("base64url");
  }
}
