import { createHash } from "node:crypto";
import {
  BadRequestException,
  ConflictException,
  ForbiddenException,
  Injectable,
  NotFoundException,
  type OnApplicationShutdown,
  type OnModuleInit,
} from "@nestjs/common";
import { z } from "zod";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import { createLogger } from "../observability/logger.js";
import { EXACT_REVISION_PROMPT_VERSION } from "../prompts/exact-revision.js";
import {
  BENCHMARK_RUBRIC_SHA256,
  BENCHMARK_RUBRIC_VERSION,
  benchmarkDatasetSchema,
} from "./benchmark.js";
import {
  createDatasetSchema,
  createVersionSchema,
  idempotencyKey,
  identifier,
  runSchema,
  version,
} from "./benchmark-administration.dto.js";
import type {
  AdministrationRequest,
  BenchmarkAdministrationExecutor,
  BenchmarkAdministrationStore,
  BenchmarkPrivacyApproval,
  GovernedBenchmarkRun,
  GovernedDataset,
} from "./benchmark-administration.types.js";

// shortcut: age only, no liveness. 200 cases x 2 attempts x 30 s is 3.3 h, 5.3 h with 35 s retry waits; add a heartbeat before raising any of these.
const STALE_RUN_MS = 6 * 60 * 60_000;

const RECOVERY_INTERVAL_MS = 60 * 60_000;

const datasetResponse = (dataset: GovernedDataset) => ({
  datasetId: dataset.datasetId,
  version: dataset.version,
  workload: dataset.workload,
  language: dataset.language,
  source: dataset.source,
  license: dataset.license,
  description: dataset.description,
  sha256: dataset.sha256,
  caseCount: dataset.caseCount,
  registeredAt: dataset.registeredAt.toISOString(),
  archivedAt: dataset.archivedAt?.toISOString() ?? null,
  previousVersion: dataset.previousVersion,
  privacyApproval: dataset.privacyApproval,
});

const fingerprint = (value: unknown): string =>
  createHash("sha256").update(JSON.stringify(value)).digest("hex");

const deterministicRunId = (actorId: string, key: string): string => {
  const value = createHash("sha256")
    .update(`${actorId}:RUN_BENCHMARK:${key}`)
    .digest("hex")
    .slice(0, 32)
    .split("");
  value[12] = "4";
  value[16] = "8";
  const hex = value.join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
};

@Injectable()
export class BenchmarkAdministrationService
  implements OnModuleInit, OnApplicationShutdown
{
  private readonly logger;
  private timer?: NodeJS.Timeout;

  constructor(
    private readonly store: BenchmarkAdministrationStore,
    private readonly executor: BenchmarkAdministrationExecutor,
    private readonly configuration: ServiceConfiguration,
  ) {
    this.logger = createLogger(configuration);
  }

  onModuleInit(): void {
    if (!this.configuration.BENCHMARK_ENABLED) return;
    const recover = () =>
      void this.logFailure("benchmark_run_recovery_failed", () =>
        this.store.recoverStaleRuns(new Date(Date.now() - STALE_RUN_MS)),
      );
    recover();
    this.timer = setInterval(recover, RECOVERY_INTERVAL_MS);
    this.timer.unref();
  }

  onApplicationShutdown(): void {
    if (this.timer) clearInterval(this.timer);
  }

  async list(request: AdministrationRequest) {
    this.assertAdmin(request);
    return { data: (await this.store.listDatasets()).map(datasetResponse) };
  }

  async inspect(
    request: AdministrationRequest,
    datasetId: string,
    datasetVersion: string,
  ) {
    this.assertAdmin(request);
    const dataset = await this.requiredDataset(datasetId, datasetVersion);
    return { ...datasetResponse(dataset), cases: dataset.cases };
  }

  async create(
    request: AdministrationRequest,
    key: string | undefined,
    body: unknown,
  ) {
    const actorId = this.assertAdmin(request);
    const parsed = this.parse(createDatasetSchema, body);
    await this.assertPrivacyApproval(parsed.cases, parsed.privacyApproval);
    return this.command(actorId, "CREATE_DATASET", key, parsed, async () => {
      const sha256 = fingerprint(parsed);
      const dataset: GovernedDataset = {
        ...parsed,
        sha256,
        caseCount: parsed.cases.length,
        registeredAt: new Date(),
        createdBy: actorId,
        archivedAt: null,
        previousVersion: null,
        activeRunCount: 0,
        privacyApproval: parsed.privacyApproval,
      };
      try {
        await this.store.insertDataset(dataset);
      } catch (error) {
        if (
          typeof error === "object" &&
          error !== null &&
          "code" in error &&
          error.code === 11000
        )
          throw new ConflictException("Dataset version already exists");
        throw error;
      }
      return datasetResponse(dataset);
    });
  }

  async createVersion(
    request: AdministrationRequest,
    key: string | undefined,
    datasetId: string,
    sourceVersion: string,
    body: unknown,
  ) {
    const actorId = this.assertAdmin(request);
    const parsed = this.parse(createVersionSchema, body);
    await this.assertPrivacyApproval(parsed.cases, parsed.privacyApproval);
    const intent = { datasetId, sourceVersion, ...parsed };
    return this.command(
      actorId,
      "CREATE_DATASET_VERSION",
      key,
      intent,
      async () => {
        const source = await this.requiredDataset(datasetId, sourceVersion);
        if (parsed.version === sourceVersion)
          throw new ConflictException("A new dataset version is required");
        const candidate = benchmarkDatasetSchema.parse({
          datasetId,
          version: parsed.version,
          workload: source.workload,
          language: source.language,
          source: source.source,
          license: source.license,
          description: parsed.description,
          cases: parsed.cases,
        });
        const dataset: GovernedDataset = {
          ...candidate,
          sha256: fingerprint(candidate),
          caseCount: candidate.cases.length,
          registeredAt: new Date(),
          createdBy: actorId,
          archivedAt: null,
          previousVersion: sourceVersion,
          activeRunCount: 0,
          privacyApproval: parsed.privacyApproval,
        };
        try {
          await this.store.insertDataset(dataset);
        } catch (error) {
          if (
            typeof error === "object" &&
            error !== null &&
            "code" in error &&
            error.code === 11000
          )
            throw new ConflictException("Dataset version already exists");
          throw error;
        }
        return datasetResponse(dataset);
      },
    );
  }

  async archive(
    request: AdministrationRequest,
    key: string | undefined,
    datasetId: string,
    datasetVersion: string,
  ) {
    const actorId = this.assertAdmin(request);
    const intent = { datasetId, datasetVersion };
    return this.command(actorId, "ARCHIVE_DATASET", key, intent, async () => {
      const current = await this.requiredDataset(datasetId, datasetVersion);
      if (current.archivedAt) return datasetResponse(current);
      const archived = await this.store.archiveDataset(
        datasetId,
        datasetVersion,
        new Date(),
      );
      if (!archived)
        throw new ConflictException(
          "Dataset has an active benchmark selection and cannot be archived",
        );
      return datasetResponse(archived);
    });
  }

  async run(
    request: AdministrationRequest,
    key: string | undefined,
    body: unknown,
  ) {
    const actorId = this.assertAdmin(request);
    const parsed = this.parse(runSchema, body);
    const parsedKey = this.parse(idempotencyKey, key);
    const candidate = this.executor.prepare(parsed.provider, parsed.model);
    const runId = deterministicRunId(actorId, parsedKey);
    return this.command(
      actorId,
      "RUN_BENCHMARK",
      parsedKey,
      parsed,
      async () => {
        const dataset = await this.store.claimDatasetForRun(
          parsed.datasetId,
          parsed.datasetVersion,
        );
        if (!dataset) {
          const current = await this.requiredDataset(
            parsed.datasetId,
            parsed.datasetVersion,
          );
          if (current.archivedAt)
            throw new ConflictException("Archived datasets cannot be selected");
          throw new ConflictException("Dataset selection is unavailable");
        }
        const run: GovernedBenchmarkRun = {
          _id: runId,
          datasetId: dataset.datasetId,
          datasetVersion: dataset.version,
          datasetSha256: dataset.sha256,
          promptVersion: EXACT_REVISION_PROMPT_VERSION,
          rubricVersion: BENCHMARK_RUBRIC_VERSION,
          rubricSha256: BENCHMARK_RUBRIC_SHA256,
          schemaVersion: 1,
          status: "RUNNING",
          candidates: [candidate],
          startedAt: new Date(),
          completedAt: null,
          failureClassification: null,
        };
        try {
          await this.store.insertRun(run);
        } catch (error) {
          await this.store.releaseDatasetRun(
            dataset.datasetId,
            dataset.version,
          );
          if (
            typeof error === "object" &&
            error !== null &&
            "code" in error &&
            error.code === 11000
          ) {
            const existing = await this.store.findRun(runId);
            if (existing) return this.runResponse(existing);
          }
          throw error;
        }
        void this.executeAcceptedRun(
          runId,
          dataset,
          parsed.provider,
          parsed.model,
        );
        return this.runResponse(run);
      },
      async () => {
        const existing = await this.store.findRun(runId);
        return existing ? this.runResponse(existing) : null;
      },
    );
  }

  private async executeAcceptedRun(
    runId: string,
    dataset: GovernedDataset,
    provider: "GEMINI" | "OPENAI" | "BEDROCK",
    model: string,
  ): Promise<void> {
    try {
      await this.executor.run(runId, dataset, provider, model);
    } catch {
      await this.logFailure("benchmark_run_mark_failed", () =>
        this.store.markRunFailed(runId, "EXECUTION_FAILED"),
      );
    }
    await this.logFailure("benchmark_dataset_release_failed", () =>
      this.store.releaseDatasetRun(dataset.datasetId, dataset.version),
    );
  }

  private async logFailure(
    event: string,
    action: () => Promise<void>,
  ): Promise<void> {
    try {
      await action();
    } catch (error) {
      this.logger.error({
        event,
        errorName: error instanceof Error ? error.name : "UnknownError",
      });
    }
  }

  async listRuns(request: AdministrationRequest) {
    this.assertAdmin(request);
    return { data: (await this.store.listRuns()).map(this.runResponse) };
  }

  async inspectRun(request: AdministrationRequest, runId: string) {
    this.assertAdmin(request);
    const run = await this.store.findRun(runId);
    if (!run) throw new NotFoundException();
    return this.runResponse(run);
  }

  async exportRun(request: AdministrationRequest, runId: string) {
    this.assertAdmin(request);
    const run = await this.store.findRun(runId);
    if (!run) throw new NotFoundException();
    return {
      exportVersion: "benchmark-aggregate-v1",
      runId: run._id,
      dataset: {
        datasetId: run.datasetId,
        version: run.datasetVersion,
        sha256: run.datasetSha256,
      },
      promptVersion: run.promptVersion,
      rubricVersion: run.rubricVersion,
      rubricSha256: run.rubricSha256,
      candidates: run.candidates,
      startedAt: run.startedAt.toISOString(),
      completedAt: run.completedAt?.toISOString() ?? null,
      status: run.status,
      failureClassification: run.failureClassification,
      aggregates: run.aggregates ?? [],
    };
  }

  private readonly runResponse = (run: GovernedBenchmarkRun) => ({
    runId: run._id,
    datasetId: run.datasetId,
    datasetVersion: run.datasetVersion,
    datasetSha256: run.datasetSha256,
    promptVersion: run.promptVersion,
    rubricVersion: run.rubricVersion,
    rubricSha256: run.rubricSha256,
    status: run.status,
    failureClassification: run.failureClassification,
    candidates: run.candidates,
    aggregates: run.aggregates ?? [],
    startedAt: run.startedAt.toISOString(),
    completedAt: run.completedAt?.toISOString() ?? null,
  });

  private assertAdmin(request: AdministrationRequest): string {
    if (!request.principal?.roles.includes("ADMIN"))
      throw new ForbiddenException();
    return request.principal.accountId;
  }

  private parse<T>(schema: z.ZodType<T>, value: unknown): T {
    const parsed = schema.safeParse(value);
    if (!parsed.success)
      throw new BadRequestException("Request validation failed");
    return parsed.data;
  }

  private async assertPrivacyApproval(
    cases: readonly unknown[],
    approval: BenchmarkPrivacyApproval,
  ): Promise<void> {
    if (fingerprint(cases) !== approval.contentSha256)
      throw new ForbiddenException(
        "Dataset content does not match the curated privacy approval",
      );
    const registered = await this.store.findPrivacyApproval(
      approval.approvalId,
    );
    if (!registered || fingerprint(registered) !== fingerprint(approval))
      throw new ForbiddenException(
        "Dataset privacy approval is not present in the curated registry",
      );
  }

  private async requiredDataset(datasetId: string, datasetVersion: string) {
    const parsedId = this.parse(identifier, datasetId);
    const parsedVersion = this.parse(version, datasetVersion);
    const dataset = await this.store.findDataset(parsedId, parsedVersion);
    if (!dataset) throw new NotFoundException();
    return dataset;
  }

  private async command<T>(
    actorId: string,
    operation: string,
    key: string | undefined,
    intent: unknown,
    action: () => Promise<T>,
    recover?: () => Promise<T | null>,
  ): Promise<T> {
    const parsedKey = this.parse(idempotencyKey, key);
    const commandId = `${actorId}:${operation}:${parsedKey}`;
    const intentFingerprint = fingerprint(intent);
    const existing = await this.store.reserveCommand({
      _id: commandId,
      actorId,
      operation,
      key: parsedKey,
      fingerprint: intentFingerprint,
      state: "PENDING",
    });
    if (existing) {
      if (existing.fingerprint !== intentFingerprint)
        throw new ConflictException("IDEMPOTENCY_CONFLICT");
      if (existing.state === "COMPLETED") return existing.response as T;
      const recovered = recover ? await recover() : null;
      if (recovered !== null) {
        await this.store.completeCommand(commandId, recovered);
        return recovered;
      }
      if (!recover)
        throw new ConflictException("IDEMPOTENCY_COMMAND_UNAVAILABLE");
    }
    try {
      const response = await action();
      await this.store.completeCommand(commandId, response);
      return response;
    } catch (error) {
      await this.store.failCommand(commandId);
      throw error;
    }
  }
}
