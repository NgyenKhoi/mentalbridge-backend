import {
  BadRequestException,
  ConflictException,
  HttpException,
  HttpStatus,
  Inject,
  Injectable,
  InternalServerErrorException,
  NotFoundException,
  ServiceUnavailableException,
} from "@nestjs/common";
import { randomUUID } from "node:crypto";
import {
  ENCRYPTION,
  type Entry,
  type JournalStore,
  type MutationCommand,
  type Request,
  type Revision,
  STORE,
} from "./journal.types.js";
import {
  createSchema,
  decodeCursor,
  encodeCursor,
  idempotencyKeySchema,
  listSchema,
  owner,
  requiredHeader,
  reviseSchema,
  revisionHeaderSchema,
  uuid,
} from "./journal.dto.js";
import { JournalEncryption } from "./journal.encryption.js";

const MAX_REVISIONS = 200;

@Injectable()
export class JournalService {
  constructor(
    @Inject(STORE) private readonly store: JournalStore,
    @Inject(ENCRYPTION) private readonly encryption: JournalEncryption,
  ) {}
  private command(
    request: Request,
    operation: MutationCommand["operation"],
    value: unknown,
  ): MutationCommand {
    const key = requiredHeader(
      request,
      "idempotency-key",
      idempotencyKeySchema,
    );
    return {
      keyHash: this.encryption.keyHash(String(key)),
      fingerprint: this.encryption.fingerprint({ operation, value }),
      operation,
      recordedAt: new Date(),
    };
  }
  private replay(
    entry: Entry,
    command: MutationCommand,
  ): MutationCommand | undefined {
    const previous = entry.commands.find(
      (item) => item.keyHash === command.keyHash,
    );
    if (!previous) return undefined;
    if (
      previous.fingerprint !== command.fingerprint ||
      previous.operation !== command.operation
    )
      throw new ConflictException();
    return previous;
  }
  private revision(entry: Entry, number = entry.currentRevision): Revision {
    const revision = entry.revisions.find((item) => item.revision === number);
    if (!revision) throw new InternalServerErrorException();
    return revision;
  }
  private output(
    entry: Entry,
    revisionNumber = entry.currentRevision,
    updatedAt?: Date,
    tags = entry.tags,
    analysisState = entry.analysisState,
  ) {
    const revision = this.revision(entry, revisionNumber);
    const text = this.encryption.decrypt(
      entry.ownerAccountId,
      entry._id,
      revision,
    );
    const mood = this.encryption.decryptMood(
      entry.ownerAccountId,
      entry._id,
      revision,
    );
    return {
      id: entry._id,
      ownerAccountId: entry.ownerAccountId,
      currentRevision: revisionNumber,
      occurredAt: entry.occurredAt.toISOString(),
      createdAt: entry.createdAt.toISOString(),
      updatedAt: (updatedAt ?? entry.updatedAt).toISOString(),
      deleted: false,
      tags,
      mood,
      encryption: {
        algorithm: revision.content.algorithm,
        keyId: revision.content.keyId,
        encryptedAt: revision.content.encryptedAt.toISOString(),
      },
      analysisState,
      content: { text, byteLength: revision.contentByteLength },
    };
  }
  private replayEntry(entry: Entry, command: MutationCommand) {
    if (entry.deleted || command.response?.kind !== "entry")
      throw new ConflictException();
    return this.output(
      entry,
      command.response.revision,
      command.recordedAt,
      command.response.tags,
      command.response.analysisState,
    );
  }
  private replayTombstone(entry: Entry, command: MutationCommand) {
    if (command.response?.kind !== "tombstone") throw new ConflictException();
    return {
      id: entry._id,
      ownerAccountId: entry.ownerAccountId,
      deleted: true as const,
      deletedAt: command.recordedAt.toISOString(),
    };
  }
  async create(request: Request) {
    const parsed = createSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const command = this.command(request, "create", parsed.data);
    const previousByCommand = await this.store.findByCommand(
      ownerAccountId,
      command.keyHash,
    );
    if (previousByCommand) {
      const replay = this.replay(previousByCommand, command);
      if (!replay) throw new ConflictException();
      return this.replayEntry(previousByCommand, replay);
    }
    if (
      await this.store.findByClientId(ownerAccountId, parsed.data.clientEntryId)
    )
      throw new ConflictException();
    const now = command.recordedAt;
    const id = randomUUID();
    const text = parsed.data.content.text;
    const revision: Revision = {
      revision: 1,
      createdAt: now,
      content: this.encryption.encrypt(ownerAccountId, id, 1, text),
      ...(parsed.data.mood
        ? {
            mood: this.encryption.encryptMood(
              ownerAccountId,
              id,
              1,
              parsed.data.mood,
            ),
          }
        : {}),
      contentByteLength: Buffer.byteLength(text, "utf8"),
      contentHash: this.encryption.contentHash(text),
      analysisInvalidatedAt: null,
    };
    const entry: Entry = {
      _id: id,
      ownerAccountId,
      clientEntryId: parsed.data.clientEntryId,
      currentRevision: 1,
      occurredAt: new Date(parsed.data.occurredAt),
      createdAt: now,
      updatedAt: now,
      deleted: false,
      deletedAt: null,
      tombstoneReason: null,
      tags: parsed.data.tags,
      analysisState: "not_requested",
      revisions: [revision],
      commands: [
        {
          ...command,
          response: {
            kind: "entry",
            revision: 1,
            tags: parsed.data.tags,
            analysisState: "not_requested",
          },
        },
      ],
      cursor: {
        sortOccurredAt: new Date(parsed.data.occurredAt),
        sortCreatedAt: now,
        entryId: id,
      },
    };
    try {
      return this.output(await this.store.create(entry));
    } catch (error) {
      if (!(error instanceof ConflictException)) throw error;
      const raced = await this.store.findByCommand(
        ownerAccountId,
        command.keyHash,
      );
      if (!raced) throw error;
      const replay = this.replay(raced, command);
      if (!replay) throw error;
      return this.replayEntry(raced, replay);
    }
  }
  async detail(request: Request, id: string) {
    if (!uuid.safeParse(id).success) throw new BadRequestException();
    const entry = await this.store.find(owner(request), id);
    if (!entry || entry.deleted) throw new NotFoundException();
    return this.output(entry);
  }
  async completionEvidence(request: Request, id: string) {
    if (!uuid.safeParse(id).success) throw new BadRequestException();
    const subjectUserId = owner(request);
    let entry: Entry | null;
    try {
      entry = await this.store.find(subjectUserId, id);
    } catch {
      throw new ServiceUnavailableException();
    }
    const verifiedAt = new Date();
    if (
      entry &&
      (entry.ownerAccountId !== subjectUserId ||
        entry._id !== id ||
        typeof entry.deleted !== "boolean" ||
        !(entry.createdAt instanceof Date) ||
        !Number.isFinite(entry.createdAt.getTime()) ||
        entry.createdAt > verifiedAt)
    )
      throw new ServiceUnavailableException();
    return {
      schemaVersion: "journal-entry-completion-evidence-v1" as const,
      subjectUserId,
      journalId: id,
      state: !entry ? "MISSING" : entry.deleted ? "DELETED" : "RECORDED",
      fact:
        entry && !entry.deleted
          ? {
              ownerDomain: "JOURNAL_AI" as const,
              kind: "JOURNAL_ENTRY" as const,
              factId: entry._id,
              factRevision: "1" as const,
              occurredAt: entry.createdAt.toISOString(),
            }
          : null,
      verifiedAt: verifiedAt.toISOString(),
    };
  }
  async list(request: Request, query: Record<string, string | undefined>) {
    const parsed = listSchema.safeParse(query);
    if (!parsed.success) throw new BadRequestException();
    const result = await this.store.list(
      owner(request),
      parsed.data.limit,
      decodeCursor(parsed.data.cursor),
    );
    const lastRow = result.rows.at(-1);
    return {
      items: result.rows.map((entry) => {
        const value = this.output(entry);
        return {
          ...value,
          content: {
            preview: Array.from(value.content.text).slice(0, 160).join(""),
            byteLength: value.content.byteLength,
          },
        };
      }),
      page: {
        limit: parsed.data.limit,
        hasMore: result.hasMore,
        ...(result.hasMore && lastRow
          ? { nextCursor: encodeCursor(lastRow) }
          : {}),
      },
    };
  }
  async revise(request: Request, id: string) {
    if (!uuid.safeParse(id).success) throw new BadRequestException();
    const parsed = reviseSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const expectedRevision = Number(
      requiredHeader(request, "if-match-revision", revisionHeaderSchema),
    );
    const command = this.command(request, "revise", {
      id,
      expectedRevision,
      body: parsed.data,
    });
    const entry = await this.store.find(ownerAccountId, id);
    if (!entry || entry.deleted) throw new NotFoundException();
    const replay = this.replay(entry, command);
    if (replay) return this.replayEntry(entry, replay);
    if (entry.currentRevision !== expectedRevision)
      throw new HttpException("", HttpStatus.PRECONDITION_FAILED);
    if (entry.currentRevision >= MAX_REVISIONS) throw new ConflictException();
    const now = command.recordedAt;
    const nextRevision = expectedRevision + 1;
    const text = parsed.data.content.text;
    const tags = parsed.data.tags ?? entry.tags;
    const mood =
      parsed.data.mood ??
      this.encryption.decryptMood(
        entry.ownerAccountId,
        entry._id,
        this.revision(entry),
      );
    const revision: Revision = {
      revision: nextRevision,
      createdAt: now,
      content: this.encryption.encrypt(ownerAccountId, id, nextRevision, text),
      ...(mood
        ? {
            mood: this.encryption.encryptMood(
              ownerAccountId,
              id,
              nextRevision,
              mood,
            ),
          }
        : {}),
      contentByteLength: Buffer.byteLength(text, "utf8"),
      contentHash: this.encryption.contentHash(text),
      analysisInvalidatedAt: now,
    };
    const analysisState =
      entry.analysisState === "not_requested" ? "not_requested" : "stale";
    const updated = await this.store.revise(
      ownerAccountId,
      id,
      expectedRevision,
      revision,
      tags,
      analysisState,
      {
        ...command,
        response: {
          kind: "entry",
          revision: nextRevision,
          tags,
          analysisState,
        },
      },
    );
    if (updated) return this.output(updated);
    const raced = await this.store.find(ownerAccountId, id);
    if (!raced || raced.deleted) throw new NotFoundException();
    const racedReplay = this.replay(raced, command);
    if (racedReplay) return this.replayEntry(raced, racedReplay);
    throw new HttpException("", HttpStatus.PRECONDITION_FAILED);
  }
  async remove(request: Request, id: string) {
    if (!uuid.safeParse(id).success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const command = this.command(request, "delete", { id });
    const entry = await this.store.find(ownerAccountId, id);
    if (!entry) throw new NotFoundException();
    const replay = this.replay(entry, command);
    if (replay) {
      await this.store.deleteAnalyses(ownerAccountId, id);
      return this.replayTombstone(entry, replay);
    }
    if (entry.deleted) {
      // Tombstones written before deletion was transactional may have leftovers.
      await this.store.deleteAnalyses(ownerAccountId, id);
      throw new NotFoundException();
    }
    const updated = await this.store.tombstone(
      ownerAccountId,
      id,
      command.recordedAt,
      { ...command, response: { kind: "tombstone" } },
    );
    if (!updated) {
      const raced = await this.store.find(ownerAccountId, id);
      const racedReplay = raced ? this.replay(raced, command) : undefined;
      if (raced && racedReplay) {
        await this.store.deleteAnalyses(ownerAccountId, id);
        return this.replayTombstone(raced, racedReplay);
      }
      throw new NotFoundException();
    }
    return this.replayTombstone(updated, {
      ...command,
      response: { kind: "tombstone" },
    });
  }
}
