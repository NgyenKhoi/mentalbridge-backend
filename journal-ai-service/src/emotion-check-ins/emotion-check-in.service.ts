import {
  BadRequestException,
  ConflictException,
  HttpException,
  HttpStatus,
  Inject,
  Injectable,
  NotFoundException,
  ServiceUnavailableException,
} from "@nestjs/common";
import { randomUUID } from "node:crypto";
import {
  assertAiContextProcessingConsent,
  type ConsentClient,
} from "../analysis/ai-consent.js";
import {
  calculateEmotionStreak,
  localDateFromOrdinal,
  localDateOrdinal,
} from "./emotion-progress.js";
import {
  type CheckInCommand,
  type CheckInRequest,
  type CheckInRevision,
  type CheckInValue,
  CLOCK,
  CONSENT,
  CRYPTO,
  type Emotion,
  type EmotionCheckInClock,
  type EmotionCheckInDocument,
  type EmotionCheckInRepository,
  REPOSITORY,
} from "./emotion-check-in.types.js";
import {
  bearerToken,
  contextQuerySchema,
  createSchema,
  idempotencyKeySchema,
  listSchema,
  localDateSchema,
  MAX_REVISIONS,
  owner,
  progressQuerySchema,
  requiredHeader,
  revisionHeaderSchema,
  timezoneSchema,
  uuid,
  valueSchema,
} from "./emotion-check-in.dto.js";
import { EmotionCheckInCrypto } from "./emotion-check-in.crypto.js";

const TOMBSTONE_RETENTION_DAYS = 30;

export const localDateFormatter = (
  timezone: string,
): ((instant: Date) => string) => {
  const formatter = new Intl.DateTimeFormat("en-US", {
    timeZone: timezone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  });
  return (instant) => {
    const parts = formatter.formatToParts(instant);
    const part = (type: Intl.DateTimeFormatPartTypes): string => {
      const value = parts.find((candidate) => candidate.type === type)?.value;
      if (!value) throw new BadRequestException();
      return value;
    };
    return `${part("year")}-${part("month")}-${part("day")}`;
  };
};

export const localDateAt = (instant: Date, timezone: string): string =>
  localDateFormatter(timezone)(instant);

@Injectable()
export class EmotionCheckInService {
  constructor(
    @Inject(REPOSITORY)
    private readonly repository: EmotionCheckInRepository,
    @Inject(CRYPTO) private readonly crypto: EmotionCheckInCrypto,
    @Inject(CONSENT) private readonly consent: ConsentClient,
    @Inject(CLOCK) private readonly clock: EmotionCheckInClock,
  ) {}

  private command(
    request: CheckInRequest,
    operation: CheckInCommand["operation"],
    value: unknown,
    recordedAt = this.clock.now(),
  ): CheckInCommand {
    const key = String(
      requiredHeader(request, "idempotency-key", idempotencyKeySchema),
    );
    return {
      keyHash: this.crypto.keyHash(key),
      fingerprint: this.crypto.fingerprint({ operation, value }),
      operation,
      response: { kind: "tombstone" },
      recordedAt,
    };
  }

  private replay(
    document: EmotionCheckInDocument,
    command: CheckInCommand,
  ): CheckInCommand | undefined {
    const previous = document.commands.find(
      (candidate) => candidate.keyHash === command.keyHash,
    );
    if (!previous) return undefined;
    if (
      previous.operation !== command.operation ||
      previous.fingerprint !== command.fingerprint
    )
      throw new ConflictException();
    return previous;
  }

  private assertCurrentLocalDay(localDate: string, timezone: string): void {
    if (localDateAt(this.clock.now(), timezone) !== localDate)
      throw new BadRequestException();
  }

  private revision(
    document: EmotionCheckInDocument,
    revisionNumber = document.currentRevision,
  ): CheckInRevision {
    const revision = document.revisions.find(
      (candidate) => candidate.revision === revisionNumber,
    );
    if (!revision) throw new ServiceUnavailableException();
    return revision;
  }

  private output(
    document: EmotionCheckInDocument,
    revisionNumber = document.currentRevision,
  ) {
    const revision = this.revision(document, revisionNumber);
    const value = this.crypto.decrypt(
      document.ownerAccountId,
      document.localDate,
      revision,
    );
    return {
      id: document._id,
      localDate: document.localDate,
      timezone: document.timezone,
      emotion: value.emotion,
      intensity: value.intensity,
      factors: value.factors,
      note: value.note,
      sourceLabel: "SELF_REPORTED_EMOTION" as const,
      clinicalUse: "NOT_A_DIAGNOSIS_OR_SAFETY_CLASSIFIER" as const,
      revision: revision.revision,
      recordedAt: revision.recordedAt.toISOString(),
      createdAt: document.createdAt.toISOString(),
      updatedAt: revision.recordedAt.toISOString(),
    };
  }

  async create(request: CheckInRequest) {
    const parsed = createSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const value: CheckInValue = {
      emotion: parsed.data.emotion,
      intensity: parsed.data.intensity,
      factors: parsed.data.factors,
      note: parsed.data.note,
    };
    const command = this.command(request, "create", parsed.data);
    const previousByCommand = await this.repository.findByCommand(
      ownerAccountId,
      command.keyHash,
    );
    if (previousByCommand) {
      const replay = this.replay(previousByCommand, command);
      if (previousByCommand.deleted || replay?.response.kind !== "check-in")
        throw new ConflictException();
      return this.output(previousByCommand, replay.response.revision);
    }
    this.assertCurrentLocalDay(parsed.data.localDate, parsed.data.timezone);
    const now = command.recordedAt;
    const revision: CheckInRevision = {
      revision: 1,
      recordedAt: now,
      payload: this.crypto.encrypt(
        ownerAccountId,
        parsed.data.localDate,
        1,
        value,
      ),
    };
    const document: EmotionCheckInDocument = {
      _id: randomUUID(),
      ownerAccountId,
      localDate: parsed.data.localDate,
      timezone: parsed.data.timezone,
      currentRevision: 1,
      revisions: [revision],
      commands: [
        {
          ...command,
          response: { kind: "check-in", revision: 1 },
        },
      ],
      createdAt: now,
      updatedAt: now,
      deleted: false,
      deletedAt: null,
      purgeAfter: null,
    };
    try {
      return this.output(await this.repository.create(document));
    } catch (error) {
      if (!(error instanceof ConflictException)) throw error;
      const raced = await this.repository.findByCommand(
        ownerAccountId,
        command.keyHash,
      );
      if (!raced) throw error;
      const replay = this.replay(raced, command);
      if (raced.deleted || replay?.response.kind !== "check-in") throw error;
      return this.output(raced, replay.response.revision);
    }
  }

  async get(request: CheckInRequest, localDate: string) {
    if (!localDateSchema.safeParse(localDate).success)
      throw new BadRequestException();
    const document = await this.repository.find(owner(request), localDate);
    if (!document || document.deleted) throw new NotFoundException();
    return this.output(document);
  }

  async completionEvidence(request: CheckInRequest, localDate: string) {
    if (!localDateSchema.safeParse(localDate).success)
      throw new BadRequestException();
    const subjectUserId = owner(request);
    let document: EmotionCheckInDocument | null;
    try {
      document = await this.repository.find(subjectUserId, localDate);
    } catch {
      throw new ServiceUnavailableException();
    }
    const verifiedAt = this.clock.now();
    if (
      document &&
      (document.ownerAccountId !== subjectUserId ||
        document.localDate !== localDate ||
        !uuid.safeParse(document._id).success ||
        !timezoneSchema.safeParse(document.timezone).success ||
        !Number.isFinite(document.createdAt.getTime()) ||
        document.createdAt > verifiedAt)
    )
      throw new ServiceUnavailableException();
    return {
      schemaVersion: "emotion-check-in-completion-evidence-v1" as const,
      subjectUserId,
      localDate,
      state: !document ? "MISSING" : document.deleted ? "DELETED" : "RECORDED",
      fact:
        document && !document.deleted
          ? {
              ownerDomain: "JOURNAL_AI" as const,
              kind: "EMOTION_CHECK_IN" as const,
              factId: document._id,
              factRevision: "1" as const,
              occurredAt: document.createdAt.toISOString(),
              timezone: document.timezone,
            }
          : null,
      verifiedAt: verifiedAt.toISOString(),
    };
  }

  async list(
    request: CheckInRequest,
    query: Record<string, string | undefined>,
  ) {
    const parsed = listSchema.safeParse(query);
    if (!parsed.success) throw new BadRequestException();
    const result = await this.repository.list(
      owner(request),
      parsed.data.limit,
      parsed.data.before,
    );
    const last = result.rows.at(-1);
    return {
      items: result.rows.map((document) => this.output(document)),
      page: {
        limit: parsed.data.limit,
        hasMore: result.hasMore,
        ...(result.hasMore && last ? { nextBefore: last.localDate } : {}),
      },
      label: "SELF_REPORTED_EMOTION" as const,
      interpretation: "NOT_DIAGNOSIS_OR_RECOVERY" as const,
    };
  }

  async progress(
    request: CheckInRequest,
    query: Record<string, string | undefined>,
  ) {
    const parsed = progressQuerySchema.safeParse(query);
    if (!parsed.success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const asOfLocalDate = localDateAt(this.clock.now(), parsed.data.timezone);
    const asOfOrdinal = localDateOrdinal(asOfLocalDate);
    const startLocalDate = localDateFromOrdinal(asOfOrdinal - 29);
    const snapshot = await this.repository.progressSnapshot(
      ownerAccountId,
      startLocalDate,
      asOfLocalDate,
    );
    const streak = calculateEmotionStreak(snapshot.dates, asOfLocalDate);

    const recent = snapshot.rows.map((document) => {
      const output = this.output(document);
      return { localDate: output.localDate, emotion: output.emotion };
    });
    const windows = ([7, 14, 30] as const).map((days) => {
      const windowStartOrdinal = asOfOrdinal - days + 1;
      const items = recent.filter(
        (item) => localDateOrdinal(item.localDate) >= windowStartOrdinal,
      );
      const distribution: Record<Emotion, number> = {
        GREAT: 0,
        GOOD: 0,
        OKAY: 0,
        LOW: 0,
        VERY_LOW: 0,
      };
      for (const item of items) distribution[item.emotion] += 1;
      return {
        days,
        startLocalDate: localDateFromOrdinal(windowStartOrdinal),
        endLocalDate: asOfLocalDate,
        checkedInDays: items.length,
        totalDays: days,
        distribution,
      };
    });
    const current = recent.find((item) => item.localDate === asOfLocalDate);
    return {
      asOfLocalDate,
      timezone: parsed.data.timezone,
      currentEmotion: current?.emotion ?? null,
      currentStreak: streak.currentStreak,
      longestStreak: streak.longestStreak,
      windows,
      label: "SELF_REPORTED_EMOTION" as const,
      interpretation: "FACTUAL_COUNTS_NOT_DIAGNOSIS_OR_RECOVERY" as const,
    };
  }

  async update(request: CheckInRequest, localDate: string) {
    if (!localDateSchema.safeParse(localDate).success)
      throw new BadRequestException();
    const parsed = valueSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    const ownerAccountId = owner(request);
    const expectedRevision = Number(
      requiredHeader(request, "if-match-revision", revisionHeaderSchema),
    );
    const command = this.command(request, "update", {
      localDate,
      expectedRevision,
      body: parsed.data,
    });
    const document = await this.repository.find(ownerAccountId, localDate);
    if (!document || document.deleted) throw new NotFoundException();
    const replay = this.replay(document, command);
    if (replay) {
      if (replay.response.kind !== "check-in") throw new ConflictException();
      return this.output(document, replay.response.revision);
    }
    this.assertCurrentLocalDay(localDate, document.timezone);
    if (document.currentRevision !== expectedRevision)
      throw new HttpException("", HttpStatus.PRECONDITION_FAILED);
    if (document.currentRevision >= MAX_REVISIONS)
      throw new ConflictException();
    const nextRevision = expectedRevision + 1;
    const revision: CheckInRevision = {
      revision: nextRevision,
      recordedAt: command.recordedAt,
      payload: this.crypto.encrypt(ownerAccountId, localDate, nextRevision, {
        emotion: parsed.data.emotion,
        intensity: parsed.data.intensity,
        factors: parsed.data.factors,
        note: parsed.data.note,
      }),
    };
    const updated = await this.repository.update(
      ownerAccountId,
      localDate,
      expectedRevision,
      revision,
      {
        ...command,
        response: { kind: "check-in", revision: nextRevision },
      },
    );
    if (updated) return this.output(updated);
    const raced = await this.repository.find(ownerAccountId, localDate);
    if (!raced || raced.deleted) throw new NotFoundException();
    const racedReplay = this.replay(raced, command);
    if (racedReplay?.response.kind === "check-in")
      return this.output(raced, racedReplay.response.revision);
    throw new HttpException("", HttpStatus.PRECONDITION_FAILED);
  }

  async remove(request: CheckInRequest, localDate: string) {
    if (!localDateSchema.safeParse(localDate).success)
      throw new BadRequestException();
    const ownerAccountId = owner(request);
    const command = this.command(request, "delete", { localDate });
    const document = await this.repository.find(ownerAccountId, localDate);
    if (!document) throw new NotFoundException();
    const replay = this.replay(document, command);
    if (replay?.response.kind === "tombstone")
      return {
        localDate,
        deleted: true as const,
        deletedAt: replay.recordedAt.toISOString(),
      };
    if (document.deleted) throw new NotFoundException();
    const purgeAfter = new Date(command.recordedAt);
    purgeAfter.setUTCDate(purgeAfter.getUTCDate() + TOMBSTONE_RETENTION_DAYS);
    const deleted = await this.repository.tombstone(
      ownerAccountId,
      localDate,
      command.recordedAt,
      purgeAfter,
      { ...command, response: { kind: "tombstone" } },
    );
    if (!deleted) {
      const raced = await this.repository.find(ownerAccountId, localDate);
      const racedReplay = raced ? this.replay(raced, command) : undefined;
      if (racedReplay?.response.kind === "tombstone")
        return {
          localDate,
          deleted: true as const,
          deletedAt: racedReplay.recordedAt.toISOString(),
        };
      throw new NotFoundException();
    }
    return {
      localDate,
      deleted: true as const,
      deletedAt: command.recordedAt.toISOString(),
    };
  }

  async context(
    request: CheckInRequest,
    query: Record<string, string | undefined>,
  ) {
    const parsed = contextQuerySchema.safeParse(query);
    if (!parsed.success) throw new BadRequestException();
    const bearer = bearerToken(request);
    await assertAiContextProcessingConsent(
      this.consent,
      bearer,
      request.id ?? randomUUID(),
    );
    const result = await this.repository.list(
      owner(request),
      parsed.data.limit,
    );
    const decision = await assertAiContextProcessingConsent(
      this.consent,
      bearer,
      request.id ?? randomUUID(),
    );
    return {
      purpose: parsed.data.purpose,
      consent: {
        type: "AI_CONTEXT_PROCESSING" as const,
        policyVersion: decision.policyVersion ?? null,
        decidedAt: decision.decidedAt ?? null,
      },
      items: result.rows.map((document) => {
        const output = this.output(document);
        return {
          localDate: output.localDate,
          timezone: output.timezone,
          emotion: output.emotion,
          intensity: output.intensity,
          sourceLabel: output.sourceLabel,
          revision: output.revision,
          recordedAt: output.recordedAt,
        };
      }),
    };
  }
}
