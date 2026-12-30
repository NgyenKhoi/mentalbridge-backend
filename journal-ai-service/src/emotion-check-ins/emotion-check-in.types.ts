import { Binary } from "mongodb";
import type { ConsentClient } from "../analysis/ai-consent.js";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";

export const REPOSITORY = "EMOTION_CHECK_IN_REPOSITORY";

export const CRYPTO = "EMOTION_CHECK_IN_CRYPTO";

export const CONSENT = "EMOTION_CHECK_IN_CONSENT";

export const CLOCK = "EMOTION_CHECK_IN_CLOCK";

export const EMOTIONS = ["GREAT", "GOOD", "OKAY", "LOW", "VERY_LOW"] as const;

export type Emotion = (typeof EMOTIONS)[number];

export const EMOTION_INFLUENCE_FACTORS = [
  "sleep",
  "work",
  "study",
  "family",
  "friends",
  "health",
  "other",
] as const;

export type EmotionInfluenceFactor = (typeof EMOTION_INFLUENCE_FACTORS)[number];

export interface EncryptedCheckInPayload {
  ciphertext: Buffer | Binary;
  iv: Buffer | Binary;
  tag: Buffer | Binary;
  algorithm: "AES-256-GCM";
  keyId: string;
  encryptedAt: Date;
}

export interface CheckInValue {
  emotion: Emotion;
  intensity: number;
  factors: EmotionInfluenceFactor[];
  note: string | null;
}

export interface CheckInRevision {
  revision: number;
  recordedAt: Date;
  payload: EncryptedCheckInPayload;
}

export interface CheckInCommand {
  keyHash: string;
  fingerprint: string;
  operation: "create" | "update" | "delete";
  response: { kind: "check-in"; revision: number } | { kind: "tombstone" };
  recordedAt: Date;
}

export interface EmotionCheckInDocument {
  _id: string;
  ownerAccountId: string;
  localDate: string;
  timezone: string;
  currentRevision: number;
  revisions: CheckInRevision[];
  commands: CheckInCommand[];
  createdAt: Date;
  updatedAt: Date;
  deleted: boolean;
  deletedAt: Date | null;
  purgeAfter: Date | null;
}

export interface EmotionCheckInRepository {
  create(value: EmotionCheckInDocument): Promise<EmotionCheckInDocument>;
  find(
    ownerAccountId: string,
    localDate: string,
  ): Promise<EmotionCheckInDocument | null>;
  findByCommand(
    ownerAccountId: string,
    keyHash: string,
  ): Promise<EmotionCheckInDocument | null>;
  list(
    ownerAccountId: string,
    limit: number,
    before?: string,
  ): Promise<{ rows: EmotionCheckInDocument[]; hasMore: boolean }>;
  progressSnapshot(
    ownerAccountId: string,
    startLocalDate: string,
    endLocalDate: string,
  ): Promise<{ dates: string[]; rows: EmotionCheckInDocument[] }>;
  update(
    ownerAccountId: string,
    localDate: string,
    expectedRevision: number,
    revision: CheckInRevision,
    command: CheckInCommand,
  ): Promise<EmotionCheckInDocument | null>;
  tombstone(
    ownerAccountId: string,
    localDate: string,
    deletedAt: Date,
    purgeAfter: Date,
    command: CheckInCommand,
  ): Promise<EmotionCheckInDocument | null>;
}

export interface EmotionCheckInClock {
  now(): Date;
}

export interface EmotionCheckInDependencies {
  repository?: EmotionCheckInRepository;
  consentClient?: ConsentClient;
  clock?: EmotionCheckInClock;
}

export interface CheckInRequest extends AuthenticatedRequest {
  readonly id?: string;
  body: unknown;
}
