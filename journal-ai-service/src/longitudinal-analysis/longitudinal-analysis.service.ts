import {
  BadRequestException,
  ConflictException,
  ForbiddenException,
  Inject,
  Injectable,
  NotFoundException,
  ServiceUnavailableException,
  UnauthorizedException,
} from "@nestjs/common";
import { createHmac, randomUUID } from "node:crypto";
import type { ConsentClient, ConsentDecision } from "../analysis/ai-consent.js";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type { LongitudinalPromptCoverage } from "../prompts/longitudinal.js";
import {
  CONSENT_CLIENT,
  type LongitudinalAnalysisJob,
  type LongitudinalAnalysisRepository,
  type LongitudinalAnalysisResult,
  type LongitudinalPeriod,
  type LongitudinalRequest,
  type LongitudinalSourceRevision,
  REPOSITORY,
  SourceLimitExceededError,
  WORKER,
} from "./longitudinal-analysis.types.js";
import {
  bearerToken,
  createRequestSchema,
  idempotencyKeySchema,
  requestHeader,
  requestOwner,
  uuid,
} from "./longitudinal-analysis.dto.js";
import { LongitudinalAnalysisWorker } from "./longitudinal-analysis.worker.js";

const DAY_MS = 24 * 60 * 60 * 1_000;

const MIN_PERIOD_MS = 7 * DAY_MS;

const MAX_PERIOD_MS = 31 * DAY_MS;

const MIN_SOURCES_PER_PERIOD = 3;

const MAX_COVERAGE_RATIO = 2;

const digest = (key: Buffer, value: string): string =>
  createHmac("sha256", key).update(value).digest("base64url");

const publicPeriod = (period: LongitudinalPeriod) => ({
  startAt: period.startAt.toISOString(),
  endAt: period.endAt.toISOString(),
});

const publicSource = (source: LongitudinalSourceRevision) => ({
  journalId: source.journalId,
  journalRevision: source.journalRevision,
  period: source.period,
});

@Injectable()
export class LongitudinalAnalysisService {
  constructor(
    @Inject(REPOSITORY)
    private readonly repository: LongitudinalAnalysisRepository,
    @Inject(CONSENT_CLIENT) private readonly consent: ConsentClient,
    @Inject(WORKER) private readonly worker: LongitudinalAnalysisWorker,
    private readonly configuration: Configuration,
  ) {}

  async create(request: LongitudinalRequest) {
    const parsed = createRequestSchema.safeParse(request.body);
    const key = idempotencyKeySchema.safeParse(
      requestHeader(request, "idempotency-key"),
    );
    if (!parsed.success || !key.success) throw new BadRequestException();
    const now = new Date();
    const previousPeriod = this.period(parsed.data.previousPeriod);
    const currentPeriod = this.period(parsed.data.currentPeriod);
    this.validatePeriods(previousPeriod, currentPeriod, now);
    const excludedJournalIds = [...new Set(parsed.data.excludedJournalIds)];
    if (excludedJournalIds.length !== parsed.data.excludedJournalIds.length)
      throw new BadRequestException();
    const ownerAccountId = requestOwner(request);
    const fingerprint = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      JSON.stringify({
        operation: "analyze-longitudinal-context",
        previousPeriod: publicPeriod(previousPeriod),
        currentPeriod: publicPeriod(currentPeriod),
        excludedJournalIds: [...excludedJournalIds].sort(),
      }),
    );
    const keyHash = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      key.data,
    );
    const existing = await this.repository.findByKey(ownerAccountId, keyHash);
    if (existing) {
      if (existing.fingerprint !== fingerprint) throw new ConflictException();
      if (existing.status === "QUEUED" || existing.status === "RUNNING") {
        await this.authorizeAndDispatch(
          existing._id,
          bearerToken(request),
          request.id ?? randomUUID(),
        );
      }
      return this.output(
        existing,
        await this.repository.findResult(existing._id),
      );
    }
    const bearer = bearerToken(request);
    await this.requireConsent(bearer, request.id ?? randomUUID(), false);
    let sourceJournalRevisions: LongitudinalSourceRevision[];
    try {
      sourceJournalRevisions = await this.repository.selectSources(
        ownerAccountId,
        previousPeriod,
        currentPeriod,
        excludedJournalIds,
      );
    } catch (error) {
      if (error instanceof SourceLimitExceededError)
        throw new BadRequestException();
      throw error;
    }
    const dataCoverage = this.coverage(sourceJournalRevisions);
    const job: LongitudinalAnalysisJob = {
      _id: randomUUID(),
      ownerAccountId,
      keyHash,
      fingerprint,
      previousPeriod,
      currentPeriod,
      excludedJournalIds,
      sourceJournalRevisions,
      dataCoverage,
      status: "QUEUED",
      attemptCount: 0,
      nextAttemptAt: now,
      leaseOwner: null,
      leaseExpiresAt: null,
      terminalReason: null,
      resultId: null,
      route: null,
      createdAt: now,
      updatedAt: now,
      completedAt: null,
    };
    try {
      await this.repository.create(job);
    } catch (error) {
      if ((error as { code?: number }).code !== 11_000) throw error;
      const raced = await this.repository.findByKey(ownerAccountId, keyHash);
      if (raced?.fingerprint !== fingerprint) throw new ConflictException();
      if (raced.status === "QUEUED" || raced.status === "RUNNING")
        this.worker.dispatch(raced._id, bearer, request.id ?? randomUUID());
      return this.output(raced, await this.repository.findResult(raced._id));
    }
    this.worker.dispatch(job._id, bearer, request.id ?? randomUUID());
    return this.output(job, null);
  }

  async get(request: LongitudinalRequest, jobId: string) {
    if (!uuid.safeParse(jobId).success) throw new BadRequestException();
    const job = await this.repository.findOwned(requestOwner(request), jobId);
    if (!job) throw new NotFoundException();
    return this.output(job, await this.repository.findResult(job._id));
  }

  async getForCare(
    request: LongitudinalRequest,
    userId: string,
    analysisId: string,
    purpose: string | undefined,
  ) {
    if (
      !uuid.safeParse(userId).success ||
      !uuid.safeParse(analysisId).success ||
      purpose !== "REASSESSMENT_SUMMARY"
    )
      throw new BadRequestException();
    if (requestOwner(request) !== userId) throw new NotFoundException();
    await this.requireConsent(
      bearerToken(request),
      request.id ?? randomUUID(),
      true,
    );
    const result = await this.repository.findResultByAnalysisId(
      userId,
      analysisId,
    );
    if (!result) throw new NotFoundException();
    await this.requireConsent(
      bearerToken(request),
      request.id ?? randomUUID(),
      true,
    );
    return this.evidence(result);
  }

  private period(value: {
    startAt: string;
    endAt: string;
  }): LongitudinalPeriod {
    return { startAt: new Date(value.startAt), endAt: new Date(value.endAt) };
  }

  private validatePeriods(
    previous: LongitudinalPeriod,
    current: LongitudinalPeriod,
    now: Date,
  ): void {
    const previousDuration =
      previous.endAt.getTime() - previous.startAt.getTime();
    const currentDuration = current.endAt.getTime() - current.startAt.getTime();
    if (
      previousDuration < MIN_PERIOD_MS ||
      previousDuration > MAX_PERIOD_MS ||
      currentDuration !== previousDuration ||
      previous.endAt > current.startAt ||
      current.endAt > now
    )
      throw new BadRequestException();
  }

  private coverage(
    sources: readonly LongitudinalSourceRevision[],
  ): LongitudinalPromptCoverage {
    const previousPeriodJournalEntryCount = sources.filter(
      (source) => source.period === "PREVIOUS",
    ).length;
    const currentPeriodJournalEntryCount =
      sources.length - previousPeriodJournalEntryCount;
    const smaller = Math.min(
      previousPeriodJournalEntryCount,
      currentPeriodJournalEntryCount,
    );
    const larger = Math.max(
      previousPeriodJournalEntryCount,
      currentPeriodJournalEntryCount,
    );
    return {
      previousPeriodJournalEntryCount,
      currentPeriodJournalEntryCount,
      sufficientForComparison:
        smaller >= MIN_SOURCES_PER_PERIOD &&
        larger <= smaller * MAX_COVERAGE_RATIO,
    };
  }

  private async authorizeAndDispatch(
    jobId: string,
    bearer: string,
    correlationId: string,
  ): Promise<void> {
    await this.requireConsent(bearer, correlationId, false);
    this.worker.dispatch(jobId, bearer, correlationId);
  }

  private async requireConsent(
    bearer: string,
    correlationId: string,
    read: boolean,
  ): Promise<void> {
    let decision: ConsentDecision;
    try {
      decision = (await this.consent.snapshot(bearer, correlationId)).context;
    } catch (error) {
      if (error instanceof UnauthorizedException) throw error;
      throw new ServiceUnavailableException({ code: "CONSENT_UNAVAILABLE" });
    }
    if (!decision.authorized) {
      if (read)
        throw new ForbiddenException({ code: "AI_CONTEXT_CONSENT_REQUIRED" });
      throw new ConflictException({ code: "AI_CONTEXT_CONSENT_REQUIRED" });
    }
  }

  private evidence(result: LongitudinalAnalysisResult) {
    return {
      analysisId: result.analysisId,
      previousPeriod: publicPeriod(result.previousPeriod),
      currentPeriod: publicPeriod(result.currentPeriod),
      sourceJournalRevisions: result.sourceJournalRevisions.map(publicSource),
      ...result.result,
      dataCoverage: result.dataCoverage,
      provider: result.provider,
      model: result.model,
      promptVersion: result.promptVersion,
      schemaVersion: result.schemaVersion,
      createdAt: result.createdAt.toISOString(),
    };
  }

  private output(
    job: LongitudinalAnalysisJob,
    result: LongitudinalAnalysisResult | null,
  ) {
    return {
      jobId: job._id,
      previousPeriod: publicPeriod(job.previousPeriod),
      currentPeriod: publicPeriod(job.currentPeriod),
      sourceJournalRevisions: job.sourceJournalRevisions.map(publicSource),
      dataCoverage: job.dataCoverage,
      status:
        job.status === "QUEUED" || job.status === "RUNNING"
          ? ("RUNNING" as const)
          : job.status,
      attemptCount: job.attemptCount,
      terminalReason: job.terminalReason,
      result: result ? this.evidence(result) : null,
      createdAt: job.createdAt.toISOString(),
      updatedAt: job.updatedAt.toISOString(),
      completedAt: job.completedAt?.toISOString() ?? null,
    };
  }
}
