import { Binary } from "mongodb";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";

export const STORE = "JOURNAL_STORE";

export const ENCRYPTION = "JOURNAL_ENCRYPTION";

export interface Request extends AuthenticatedRequest {
  body: unknown;
}

export interface EncryptedContent {
  ciphertext: Buffer | Binary;
  iv: Buffer | Binary;
  tag: Buffer | Binary;
  algorithm: "AES-256-GCM";
  keyId: string;
  encryptedAt: Date;
}

export interface Revision {
  revision: number;
  createdAt: Date;
  content: EncryptedContent;
  mood?: EncryptedContent;
  contentByteLength: number;
  contentHash: string;
  analysisInvalidatedAt: Date | null;
}

export type JournalMood = "GREAT" | "GOOD" | "OKAY" | "LOW" | "VERY_LOW";

export interface MutationCommand {
  keyHash: string;
  fingerprint: string;
  operation: "create" | "revise" | "delete";
  response?:
    | {
        kind: "entry";
        revision: number;
        tags: string[];
        analysisState: "not_requested" | "current" | "stale";
      }
    | { kind: "tombstone" };
  recordedAt: Date;
}

export interface Entry {
  _id: string;
  ownerAccountId: string;
  clientEntryId: string;
  currentRevision: number;
  occurredAt: Date;
  createdAt: Date;
  updatedAt: Date;
  deleted: boolean;
  deletedAt?: Date | null;
  deletedBy?: string;
  tombstoneReason?: "owner_deleted" | "retention_expired" | null;
  tags: string[];
  analysisState: "not_requested" | "current" | "stale";
  revisions: Revision[];
  commands: MutationCommand[];
  cursor: { sortOccurredAt: Date; sortCreatedAt: Date; entryId: string };
}

export interface JournalCursor {
  sortOccurredAt: Date;
  sortCreatedAt: Date;
  entryId: string;
}

export interface JournalStore {
  create(entry: Entry): Promise<Entry>;
  find(owner: string, id: string): Promise<Entry | null>;
  findByClientId(owner: string, id: string): Promise<Entry | null>;
  findByCommand(owner: string, keyHash: string): Promise<Entry | null>;
  list(
    owner: string,
    limit: number,
    cursor?: JournalCursor,
  ): Promise<{ rows: Entry[]; hasMore: boolean }>;
  revise(
    owner: string,
    id: string,
    expectedRevision: number,
    revision: Revision,
    tags: string[],
    analysisState: Entry["analysisState"],
    command: MutationCommand,
  ): Promise<Entry | null>;
  /** Also deletes every dependent analysis, in the same transaction. */
  tombstone(
    owner: string,
    id: string,
    deletedAt: Date,
    command: MutationCommand,
  ): Promise<Entry | null>;
  deleteAnalyses(owner: string, id: string): Promise<void>;
}
