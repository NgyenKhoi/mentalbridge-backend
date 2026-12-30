import {
  BadRequestException,
  ConflictException,
  Inject,
  Injectable,
  NotFoundException,
  ServiceUnavailableException,
  UnauthorizedException,
} from "@nestjs/common";
import { createHmac, randomUUID } from "node:crypto";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type { ConsentClient, ConsentDecision } from "./ai-consent.js";
import {
  ANALYSIS_REPOSITORY,
  ANALYSIS_WORKER,
  type AnalysisJob,
  type AnalysisRepository,
  type AnalysisRequest,
  type AnalysisResult,
  CONSENT_CLIENT,
} from "./analysis.types.js";
import {
  bearerToken,
  idempotencyKeySchema,
  requestHeader,
  requestOwner,
  revisionSchema,
  uuid,
} from "./analysis.dto.js";
import { AnalysisWorker } from "./analysis.worker.js";

const digest = (key: Buffer, value: string): string =>
  createHmac("sha256", key).update(value).digest("base64url");

@Injectable()
export class AnalysisService {
  constructor(
    @Inject(ANALYSIS_REPOSITORY)
    private readonly repository: AnalysisRepository,
    @Inject(CONSENT_CLIENT) private readonly consent: ConsentClient,
    @Inject(ANALYSIS_WORKER) private readonly worker: AnalysisWorker,
    private readonly configuration: Configuration,
  ) {}

  async create(
    request: AnalysisRequest,
    journalIdValue: string,
    revisionValue: string,
  ) {
    const journalId = uuid.safeParse(journalIdValue);
    const revision = revisionSchema.safeParse(revisionValue);
    const key = idempotencyKeySchema.safeParse(
      requestHeader(request, "idempotency-key"),
    );
    if (!journalId.success || !revision.success || !key.success)
      throw new BadRequestException();
    const ownerAccountId = requestOwner(request);
    const fingerprint = digest(
      this.configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
      JSON.stringify({
        operation: "analyze-exact-revision",
        journalId: journalId.data,
        revision: revision.data,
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
        const bearer = bearerToken(request);
        await this.authorizeAndDispatch(
          existing._id,
          bearer,
          request.id ?? randomUUID(),
        );
      }
      return this.output(
        existing,
        await this.repository.findResult(existing._id),
      );
    }
    const bearer = bearerToken(request);
    const correlationId = request.id ?? randomUUID();
    await this.assertContextConsent(bearer, correlationId);
    const source = await this.repository.source(
      ownerAccountId,
      journalId.data,
      revision.data,
      async () => {
        await this.assertContextConsent(bearer, correlationId);
        return true;
      },
    );
    if (source.state === "MISSING" || source.state === "DELETED")
      throw new NotFoundException();
    if (source.state !== "CURRENT") throw new ConflictException();
    const now = new Date();
    const job: AnalysisJob = {
      _id: randomUUID(),
      ownerAccountId,
      journalId: journalId.data,
      journalRevision: revision.data,
      keyHash,
      fingerprint,
      status: "QUEUED",
      attemptCount: 0,
      nextAttemptAt: now,
      leaseOwner: null,
      leaseExpiresAt: null,
      terminalReason: null,
      resultId: null,
      createdAt: now,
      updatedAt: now,
      completedAt: null,
      route: null,
    };
    try {
      await this.repository.create(job);
    } catch (error) {
      if ((error as { code?: number }).code !== 11_000) throw error;
      const raced = await this.repository.findByKey(ownerAccountId, keyHash);
      if (raced?.fingerprint !== fingerprint) throw new ConflictException();
      if (raced.status === "QUEUED" || raced.status === "RUNNING") {
        this.worker.dispatch(raced._id, bearer, correlationId);
      }
      return this.output(raced, await this.repository.findResult(raced._id));
    }
    this.worker.dispatch(job._id, bearer, correlationId);
    return this.output(job, null);
  }

  async get(request: AnalysisRequest, jobId: string) {
    if (!uuid.safeParse(jobId).success) throw new BadRequestException();
    const job = await this.repository.findOwned(requestOwner(request), jobId);
    if (!job) throw new NotFoundException();
    return this.output(job, await this.repository.findResult(job._id));
  }

  private async authorizeAndDispatch(
    jobId: string,
    bearer: string,
    correlationId: string,
  ): Promise<void> {
    await this.assertContextConsent(bearer, correlationId);
    this.worker.dispatch(jobId, bearer, correlationId);
  }

  private async assertContextConsent(
    bearer: string,
    correlationId: string,
  ): Promise<void> {
    let decision: ConsentDecision;
    try {
      decision = (await this.consent.snapshot(bearer, correlationId)).context;
    } catch (error) {
      if (error instanceof UnauthorizedException) throw error;
      throw new ServiceUnavailableException({ code: "CONSENT_UNAVAILABLE" });
    }
    if (!decision.authorized)
      throw new ConflictException({ code: "AI_CONTEXT_CONSENT_REQUIRED" });
  }

  private output(job: AnalysisJob, result: AnalysisResult | null) {
    return {
      jobId: job._id,
      journalId: job.journalId,
      journalRevision: job.journalRevision,
      status:
        job.status === "QUEUED" || job.status === "RUNNING"
          ? ("RUNNING" as const)
          : job.status,
      attemptCount: job.attemptCount,
      terminalReason: job.terminalReason,
      result: result
        ? {
            ...result.result,
            workload: result.workload,
            servicePlan: result.servicePlan,
            entitlementSource: result.entitlementSource,
            entitlementPolicyVersion: result.entitlementPolicyVersion,
            entitlementVersion: result.entitlementVersion,
            routingPolicyVersion: result.routingPolicyVersion,
            providerApprovalVersion: result.providerApprovalVersion,
            provider: result.provider,
            model: result.model,
            promptVersion: result.promptVersion,
            schemaVersion: result.schemaVersion,
            latencyMs: result.latencyMs,
            inputTokens: result.inputTokens,
            outputTokens: result.outputTokens,
            estimatedCostMicroUsd: result.estimatedCostMicroUsd,
            createdAt: result.createdAt.toISOString(),
          }
        : null,
      createdAt: job.createdAt.toISOString(),
      updatedAt: job.updatedAt.toISOString(),
      completedAt: job.completedAt?.toISOString() ?? null,
    };
  }
}
