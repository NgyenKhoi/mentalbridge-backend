import type { ConsentClient } from "../analysis/ai-consent.js";
import type { LongitudinalProvider } from "../llm-providers/llm-providers.js";
import type {
  EntitlementClient,
  LongitudinalAnalysisRoute,
  LongitudinalModelRouter,
} from "../model-routing/model-routing.js";
import type {
  LongitudinalPromptCoverage,
  LongitudinalPromptSource,
  LongitudinalPromptVersion,
  NormalizedLongitudinal,
} from "../prompts/longitudinal.js";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";

export const REPOSITORY = "LONGITUDINAL_ANALYSIS_REPOSITORY";

export const CONSENT_CLIENT = "LONGITUDINAL_ANALYSIS_CONSENT_CLIENT";

export const ENTITLEMENT_CLIENT = "LONGITUDINAL_ANALYSIS_ENTITLEMENT_CLIENT";

export const MODEL_ROUTER = "LONGITUDINAL_ANALYSIS_MODEL_ROUTER";

export const PROVIDER = "LONGITUDINAL_ANALYSIS_PROVIDER";

export const WORKER = "LONGITUDINAL_ANALYSIS_WORKER";

export interface LongitudinalPeriod {
  readonly startAt: Date;
  readonly endAt: Date;
}

export interface LongitudinalSourceRevision {
  readonly journalId: string;
  readonly journalRevision: number;
  readonly period: "PREVIOUS" | "CURRENT";
  readonly occurredAt: Date;
}

export type LongitudinalTerminalReason =
  | "CONSENT_REQUIRED"
  | "CONSENT_REVOKED"
  | "CONSENT_UNAVAILABLE"
  | "ENTITLEMENT_UNAVAILABLE"
  | "ENTITLEMENT_CHANGED"
  | "AUTHORIZATION_CONTEXT_LOST"
  | "SOURCE_REVISION_CHANGED"
  | "SOURCE_DELETED"
  | "PROVIDER_TIMEOUT"
  | "PROVIDER_UNAVAILABLE"
  | "INVALID_PROVIDER_RESULT"
  | "INTERNAL_ERROR";

type InternalJobStatus = "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED";

export interface LongitudinalAnalysisJob {
  _id: string;
  ownerAccountId: string;
  keyHash: string;
  fingerprint: string;
  previousPeriod: LongitudinalPeriod;
  currentPeriod: LongitudinalPeriod;
  excludedJournalIds: string[];
  sourceJournalRevisions: LongitudinalSourceRevision[];
  dataCoverage: LongitudinalPromptCoverage;
  status: InternalJobStatus;
  attemptCount: number;
  nextAttemptAt: Date;
  leaseOwner: string | null;
  leaseExpiresAt: Date | null;
  terminalReason: LongitudinalTerminalReason | null;
  resultId: string | null;
  route: LongitudinalAnalysisRoute | null;
  createdAt: Date;
  updatedAt: Date;
  completedAt: Date | null;
}

export interface LongitudinalAnalysisResult {
  _id: string;
  analysisId: string;
  jobId: string;
  userId: string;
  previousPeriod: LongitudinalPeriod;
  currentPeriod: LongitudinalPeriod;
  sourceJournalRevisions: LongitudinalSourceRevision[];
  dataCoverage: LongitudinalPromptCoverage;
  workload: "LONGITUDINAL";
  servicePlan: "FREE" | "PLUS" | "PREMIUM";
  entitlementSource: "DEFAULT_FREE" | "DEMO" | "PAID";
  entitlementPolicyVersion: string;
  entitlementVersion: number;
  routingPolicyVersion: string;
  providerApprovalVersion: string;
  provider: "DETERMINISTIC_FAKE" | "GEMINI" | "OPENAI" | "BEDROCK";
  model: string;
  promptVersion: LongitudinalPromptVersion;
  schemaVersion: 1;
  latencyMs: number;
  inputTokens: number | null;
  outputTokens: number | null;
  estimatedCostMicroUsd: number | null;
  result: NormalizedLongitudinal;
  createdAt: Date;
}

export type LongitudinalSourceLoad =
  | { readonly state: "CURRENT"; readonly sources: LongitudinalPromptSource[] }
  | {
      readonly state:
        "SOURCE_REVISION_CHANGED" | "SOURCE_DELETED" | "UNAUTHORIZED";
    };

export interface LongitudinalAnalysisRepository {
  findByKey(
    ownerAccountId: string,
    keyHash: string,
  ): Promise<LongitudinalAnalysisJob | null>;
  create(job: LongitudinalAnalysisJob): Promise<LongitudinalAnalysisJob>;
  findOwned(
    ownerAccountId: string,
    jobId: string,
  ): Promise<LongitudinalAnalysisJob | null>;
  findResult(jobId: string): Promise<LongitudinalAnalysisResult | null>;
  findResultByAnalysisId(
    ownerAccountId: string,
    analysisId: string,
  ): Promise<LongitudinalAnalysisResult | null>;
  selectSources(
    ownerAccountId: string,
    previousPeriod: LongitudinalPeriod,
    currentPeriod: LongitudinalPeriod,
    excludedJournalIds: readonly string[],
  ): Promise<LongitudinalSourceRevision[]>;
  /** `authorize` runs after the awaited read, immediately before decryption. */
  loadSources(
    ownerAccountId: string,
    sources: readonly LongitudinalSourceRevision[],
    authorize: () => Promise<boolean>,
  ): Promise<LongitudinalSourceLoad>;
  claim(
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
    jobId?: string,
    activeJobIds?: readonly string[],
  ): Promise<LongitudinalAnalysisJob | null>;
  beginAttempt(
    jobId: string,
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
  ): Promise<LongitudinalAnalysisJob | null>;
  assignRoute(
    jobId: string,
    workerId: string,
    route: LongitudinalAnalysisRoute,
    now: Date,
  ): Promise<LongitudinalAnalysisJob | null>;
  requeue(jobId: string, workerId: string, now: Date): Promise<void>;
  fail(
    jobId: string,
    workerId: string,
    reason: LongitudinalTerminalReason,
    now: Date,
  ): Promise<void>;
  succeed(
    job: LongitudinalAnalysisJob,
    workerId: string,
    result: LongitudinalAnalysisResult,
    now: Date,
  ): Promise<void>;
}

export interface LongitudinalAnalysisDependencies {
  readonly repository?: LongitudinalAnalysisRepository;
  readonly consentClient?: ConsentClient;
  readonly entitlementClient?: EntitlementClient;
  readonly router?: LongitudinalModelRouter;
  readonly provider?: LongitudinalProvider;
}

export interface LongitudinalRequest extends AuthenticatedRequest {
  readonly id?: string;
  readonly body?: unknown;
}

export class SourceLimitExceededError extends Error {}
