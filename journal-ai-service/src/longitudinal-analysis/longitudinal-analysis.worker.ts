import {
  Inject,
  Injectable,
  type OnApplicationShutdown,
  type OnModuleInit,
} from "@nestjs/common";
import { randomUUID } from "node:crypto";
import { ProviderFailure } from "../llm-providers/llm-providers.js";
import type { ConsentClient, ConsentDecision } from "../analysis/ai-consent.js";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type { LongitudinalProvider } from "../llm-providers/llm-providers.js";
import {
  sameProviderRoute,
  type EntitlementClient,
  type LongitudinalAnalysisRoute,
  type LongitudinalModelRouter,
} from "../model-routing/model-routing.js";
import { createLogger } from "../observability/logger.js";
import {
  normalizedLongitudinalSchema,
  normalizeLongitudinalOutput,
  type LongitudinalPromptCoverage,
  type NormalizedLongitudinal,
} from "../prompts/longitudinal.js";
import {
  CONSENT_CLIENT,
  ENTITLEMENT_CLIENT,
  type LongitudinalAnalysisJob,
  type LongitudinalAnalysisRepository,
  type LongitudinalTerminalReason,
  MODEL_ROUTER,
  PROVIDER,
  REPOSITORY,
} from "./longitudinal-analysis.types.js";

@Injectable()
export class LongitudinalAnalysisWorker
  implements OnModuleInit, OnApplicationShutdown
{
  private readonly activeJobIds = new Set<string>();
  private readonly retryableJobIds = new Set<string>();
  private readonly authorization = new Map<
    string,
    { bearer: string; correlationId: string; expiresAt: number }
  >();
  private timer?: NodeJS.Timeout;
  private readonly logger;

  constructor(
    @Inject(REPOSITORY)
    private readonly repository: LongitudinalAnalysisRepository,
    @Inject(CONSENT_CLIENT) private readonly consent: ConsentClient,
    @Inject(ENTITLEMENT_CLIENT)
    private readonly entitlement: EntitlementClient,
    @Inject(MODEL_ROUTER) private readonly router: LongitudinalModelRouter,
    @Inject(PROVIDER) private readonly provider: LongitudinalProvider,
    private readonly configuration: Configuration,
    private readonly attemptTimeoutMs = 30_000,
  ) {
    this.logger = createLogger(configuration);
  }

  onModuleInit(): void {
    this.timer = setInterval(() => {
      void this.runSafely();
    }, this.configuration.ANALYSIS_POLL_INTERVAL_MS);
    this.timer.unref();
  }

  onApplicationShutdown(): void {
    if (this.timer) clearInterval(this.timer);
  }

  dispatch(jobId: string, bearer: string, correlationId: string): void {
    this.purgeExpiredAuthorization();
    this.authorization.set(jobId, {
      bearer,
      correlationId,
      expiresAt: Date.now() + this.configuration.ANALYSIS_LEASE_MS * 2,
    });
    queueMicrotask(() => {
      void this.runSafely(jobId);
    });
  }

  async run(jobId?: string): Promise<void> {
    this.purgeExpiredAuthorization();
    const leaseOwner = randomUUID();
    const now = new Date();
    const job = await this.repository.claim(
      leaseOwner,
      now,
      this.leaseExpiry(now),
      jobId,
      [...this.activeJobIds],
    );
    if (!job) return;
    this.activeJobIds.add(job._id);
    try {
      await this.execute(job, leaseOwner);
    } finally {
      this.activeJobIds.delete(job._id);
    }
  }

  private leaseExpiry(now: Date): Date {
    return new Date(now.getTime() + this.configuration.ANALYSIS_LEASE_MS);
  }

  private async execute(
    job: LongitudinalAnalysisJob,
    leaseOwner: string,
  ): Promise<void> {
    const recoveredResult = await this.repository.findResult(job._id);
    if (recoveredResult) {
      await this.repository.succeed(
        job,
        leaseOwner,
        recoveredResult,
        new Date(),
      );
      this.authorization.delete(job._id);
      return;
    }
    const context = this.authorization.get(job._id);
    if (!context) {
      await this.finishFailure(job, leaseOwner, "AUTHORIZATION_CONTEXT_LOST");
      return;
    }
    // An attempt without a recorded retryable failure may have been paid for.
    if (job.attemptCount > 0 && !this.retryableJobIds.has(job._id)) {
      await this.finishFailure(job, leaseOwner, "PROVIDER_UNAVAILABLE");
      return;
    }
    const denial = await this.contextDenial(context);
    if (denial) {
      await this.finishFailure(job, leaseOwner, denial);
      return;
    }
    const latest: { denial: LongitudinalTerminalReason | null } = {
      denial: null,
    };
    const source = await this.repository.loadSources(
      job.ownerAccountId,
      job.sourceJournalRevisions,
      async () => {
        latest.denial = await this.contextDenial(context);
        return latest.denial === null;
      },
    );
    if (source.state === "UNAUTHORIZED") {
      await this.finishFailure(
        job,
        leaseOwner,
        latest.denial ?? "CONSENT_REQUIRED",
      );
      return;
    }
    if (source.state !== "CURRENT") {
      await this.finishFailure(job, leaseOwner, source.state);
      return;
    }
    let candidateRoute: LongitudinalAnalysisRoute;
    try {
      const entitlement = await this.entitlement.current(
        context.bearer,
        context.correlationId,
      );
      candidateRoute = this.router.route(entitlement);
    } catch {
      await this.finishFailure(job, leaseOwner, "ENTITLEMENT_UNAVAILABLE");
      return;
    }
    let routedJob = job;
    if (job.route) {
      if (!sameProviderRoute(job.route, candidateRoute)) {
        await this.finishFailure(job, leaseOwner, "ENTITLEMENT_CHANGED");
        return;
      }
    } else {
      const assigned = await this.repository.assignRoute(
        job._id,
        leaseOwner,
        candidateRoute,
        new Date(),
      );
      if (!assigned) {
        await this.finishFailure(job, leaseOwner, "INTERNAL_ERROR");
        return;
      }
      routedJob = assigned;
    }
    const route = routedJob.route;
    if (!route) {
      await this.finishFailure(routedJob, leaseOwner, "INTERNAL_ERROR");
      return;
    }
    const finalDenial = await this.contextDenial(context);
    if (finalDenial) {
      await this.finishFailure(routedJob, leaseOwner, finalDenial);
      return;
    }
    const attemptAt = new Date();
    const activeJob = await this.repository.beginAttempt(
      routedJob._id,
      leaseOwner,
      attemptAt,
      this.leaseExpiry(attemptAt),
    );
    if (!activeJob) {
      await this.finishFailure(routedJob, leaseOwner, "PROVIDER_UNAVAILABLE");
      return;
    }
    this.retryableJobIds.delete(job._id);
    try {
      const analysis = await this.withTimeout(
        this.provider.analyze(source.sources, job.dataCoverage, route),
      );
      const parsed = normalizedLongitudinalSchema.safeParse(
        normalizeLongitudinalOutput(analysis.output),
      );
      if (!parsed.success) {
        this.logger.warn({
          event: "longitudinal_provider_result_invalid",
          issues: parsed.error.issues.map((issue) => ({
            path: issue.path,
            code: issue.code,
          })),
        });
        await this.finishFailure(
          activeJob,
          leaseOwner,
          "INVALID_PROVIDER_RESULT",
        );
        return;
      }
      const normalized = this.enforceCoverage(parsed.data, job.dataCoverage);
      const completedAt = new Date();
      const analysisId = randomUUID();
      await this.repository.succeed(
        activeJob,
        leaseOwner,
        {
          _id: analysisId,
          analysisId,
          jobId: activeJob._id,
          userId: activeJob.ownerAccountId,
          previousPeriod: activeJob.previousPeriod,
          currentPeriod: activeJob.currentPeriod,
          sourceJournalRevisions: activeJob.sourceJournalRevisions,
          dataCoverage: activeJob.dataCoverage,
          workload: route.workload,
          servicePlan: route.servicePlan,
          entitlementSource: route.entitlementSource,
          entitlementPolicyVersion: route.entitlementPolicyVersion,
          entitlementVersion: route.entitlementVersion,
          routingPolicyVersion: route.routingPolicyVersion,
          providerApprovalVersion: route.providerApprovalVersion,
          provider: route.provider,
          model: route.model,
          promptVersion: route.promptVersion,
          schemaVersion: 1,
          latencyMs: analysis.latencyMs,
          inputTokens: analysis.usage.inputTokens,
          outputTokens: analysis.usage.outputTokens,
          estimatedCostMicroUsd: analysis.usage.estimatedCostMicroUsd,
          result: normalized,
          createdAt: completedAt,
        },
        completedAt,
      );
      this.authorization.delete(job._id);
    } catch (error) {
      const failure =
        error instanceof ProviderFailure
          ? error
          : new ProviderFailure("RETRYABLE", "UNAVAILABLE");
      this.logger.warn({
        event: "longitudinal_provider_attempt_failed",
        jobId: activeJob._id,
        attemptCount: activeJob.attemptCount,
        provider: route.provider,
        model: route.model,
        failureKind: failure.kind,
        failureReason: failure.reason,
        ...failure.diagnostics,
      });
      if (failure.kind === "RETRYABLE" && activeJob.attemptCount < 2) {
        this.retryableJobIds.add(activeJob._id);
        await this.repository.requeue(activeJob._id, leaseOwner, new Date());
        // Runs after this claim has left activeJobIds; a microtask would not.
        setImmediate(() => {
          void this.runSafely(activeJob._id);
        });
        return;
      }
      await this.finishFailure(
        activeJob,
        leaseOwner,
        failure.reason === "TIMEOUT"
          ? "PROVIDER_TIMEOUT"
          : failure.reason === "INVALID_RESULT"
            ? "INVALID_PROVIDER_RESULT"
            : "PROVIDER_UNAVAILABLE",
      );
    }
  }

  private enforceCoverage(
    result: NormalizedLongitudinal,
    coverage: LongitudinalPromptCoverage,
  ): NormalizedLongitudinal {
    if (coverage.sufficientForComparison) return result;
    return {
      ...result,
      changesComparedWithPreviousPeriod: [
        {
          signal: "AVAILABLE_JOURNAL_COVERAGE",
          direction: "INSUFFICIENT_DATA",
        },
      ],
    };
  }

  private async contextDenial(context: {
    bearer: string;
    correlationId: string;
  }): Promise<LongitudinalTerminalReason | null> {
    let consent: ConsentDecision;
    try {
      consent = (
        await this.consent.snapshot(context.bearer, context.correlationId)
      ).context;
    } catch {
      return "CONSENT_UNAVAILABLE";
    }
    if (consent.authorized) return null;
    return consent.reason === "REVOKED"
      ? "CONSENT_REVOKED"
      : "CONSENT_REQUIRED";
  }

  private async withTimeout<T>(result: Promise<T>): Promise<T> {
    let timer: NodeJS.Timeout | undefined;
    try {
      return await Promise.race([
        result,
        new Promise<never>((_resolve, reject) => {
          timer = setTimeout(() => {
            reject(new ProviderFailure("RETRYABLE", "TIMEOUT"));
          }, this.attemptTimeoutMs);
        }),
      ]);
    } finally {
      if (timer) clearTimeout(timer);
    }
  }

  private async runSafely(jobId?: string): Promise<void> {
    try {
      await this.run(jobId);
    } catch (error) {
      this.logger.error({
        event: "longitudinal_analysis_worker_iteration_failed",
        jobId,
        errorName: error instanceof Error ? error.name : "UnknownError",
      });
    }
  }

  private purgeExpiredAuthorization(): void {
    const now = Date.now();
    for (const [jobId, context] of this.authorization) {
      if (context.expiresAt <= now) this.authorization.delete(jobId);
    }
  }

  private async finishFailure(
    job: LongitudinalAnalysisJob,
    leaseOwner: string,
    reason: LongitudinalTerminalReason,
  ): Promise<void> {
    await this.repository.fail(job._id, leaseOwner, reason, new Date());
    this.authorization.delete(job._id);
    this.retryableJobIds.delete(job._id);
  }
}
