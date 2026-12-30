import { z } from "zod";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";
import type {
  BenchmarkAggregate,
  BenchmarkDataset,
  BenchmarkFailureDiagnostic,
} from "./benchmark.js";
import { privacyApprovalSchema } from "./benchmark-administration.dto.js";

export const STORE = Symbol("BENCHMARK_ADMINISTRATION_STORE");

export const EXECUTOR = Symbol("BENCHMARK_ADMINISTRATION_EXECUTOR");

export interface AdministrationRequest extends AuthenticatedRequest {
  readonly body?: unknown;
}

export interface GovernedDataset extends BenchmarkDataset {
  readonly sha256: string;
  readonly caseCount: number;
  readonly registeredAt: Date;
  readonly createdBy: string;
  readonly archivedAt: Date | null;
  readonly previousVersion: string | null;
  readonly activeRunCount: number;
  readonly privacyApproval: z.infer<typeof privacyApprovalSchema>;
}

export type BenchmarkPrivacyApproval = z.infer<typeof privacyApprovalSchema>;

export interface GovernedBenchmarkRun {
  readonly _id: string;
  readonly datasetId: string;
  readonly datasetVersion: string;
  readonly datasetSha256: string;
  readonly promptVersion: string;
  readonly rubricVersion: string;
  readonly rubricSha256: string;
  readonly schemaVersion: 1;
  readonly status: "RUNNING" | "COMPLETED" | "FAILED";
  readonly candidates: readonly {
    provider: "GEMINI" | "OPENAI" | "BEDROCK";
    model: string;
  }[];
  readonly aggregates?: readonly BenchmarkAggregate[];
  readonly startedAt: Date;
  readonly completedAt: Date | null;
  readonly failureClassification:
    "ALL_CASES_PROVIDER_FAILED" | "EXECUTION_FAILED" | null;
}

export interface CommandDocument {
  readonly _id: string;
  readonly actorId: string;
  readonly operation: string;
  readonly key: string;
  readonly fingerprint: string;
  readonly state: "PENDING" | "COMPLETED" | "FAILED";
  readonly response?: unknown;
}

export interface BenchmarkAdministrationStore {
  findPrivacyApproval(
    approvalId: string,
  ): Promise<BenchmarkPrivacyApproval | null>;
  listDatasets(): Promise<GovernedDataset[]>;
  findDataset(
    datasetId: string,
    datasetVersion: string,
  ): Promise<GovernedDataset | null>;
  insertDataset(dataset: GovernedDataset): Promise<void>;
  archiveDataset(
    datasetId: string,
    datasetVersion: string,
    at: Date,
  ): Promise<GovernedDataset | null>;
  claimDatasetForRun(
    datasetId: string,
    datasetVersion: string,
  ): Promise<GovernedDataset | null>;
  releaseDatasetRun(datasetId: string, datasetVersion: string): Promise<void>;
  insertRun(run: GovernedBenchmarkRun): Promise<void>;
  markRunFailed(
    runId: string,
    classification: "EXECUTION_FAILED",
  ): Promise<void>;
  recoverStaleRuns(startedBefore: Date): Promise<void>;
  listRuns(): Promise<GovernedBenchmarkRun[]>;
  findRun(runId: string): Promise<GovernedBenchmarkRun | null>;
  reserveCommand(command: CommandDocument): Promise<CommandDocument | null>;
  completeCommand(commandId: string, response: unknown): Promise<void>;
  failCommand(commandId: string): Promise<void>;
}

export interface BenchmarkAdministrationExecutor {
  prepare(
    provider: "GEMINI" | "OPENAI" | "BEDROCK",
    model: string,
  ): {
    provider: "GEMINI" | "OPENAI" | "BEDROCK";
    model: string;
    inputCostMicroUsdPerMillionTokens: number;
    outputCostMicroUsdPerMillionTokens: number;
  };
  run(
    runId: string,
    dataset: GovernedDataset,
    provider: "GEMINI" | "OPENAI" | "BEDROCK",
    model: string,
  ): Promise<{
    runId: string;
    status: "COMPLETED" | "FAILED";
    failureClassification:
      "ALL_CASES_PROVIDER_FAILED" | "EXECUTION_FAILED" | null;
    aggregates: BenchmarkAggregate[];
    failures: BenchmarkFailureDiagnostic[];
  }>;
}

export interface BenchmarkAdministrationDependencies {
  readonly store?: BenchmarkAdministrationStore;
  readonly executor?: BenchmarkAdministrationExecutor;
}
