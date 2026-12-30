import type { ExactRevisionProvider } from "../llm-providers/llm-providers.js";
import type {
  AnalysisRoute,
  EntitlementClient,
  ModelRouter,
} from "../model-routing/model-routing.js";
import type { NormalizedExactRevision } from "../prompts/exact-revision.js";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";
import type { ConsentClient } from "./ai-consent.js";

export const ANALYSIS_REPOSITORY = "ANALYSIS_REPOSITORY";

export const CONSENT_CLIENT = "ANALYSIS_CONSENT_CLIENT";

export const ENTITLEMENT_CLIENT = "ANALYSIS_ENTITLEMENT_CLIENT";

export const MODEL_ROUTER = "ANALYSIS_MODEL_ROUTER";

export const ANALYSIS_PROVIDER = "ANALYSIS_PROVIDER";

export const ANALYSIS_WORKER = "ANALYSIS_WORKER";

export type AnalysisTerminalReason =
  | "CONSENT_REQUIRED"
  | "CONSENT_REVOKED"
  | "CONSENT_UNAVAILABLE"
  | "ENTITLEMENT_UNAVAILABLE"
  | "ENTITLEMENT_CHANGED"
  | "AUTHORIZATION_CONTEXT_LOST"
  | "REVISION_STALE"
  | "JOURNAL_DELETED"
  | "PROVIDER_TIMEOUT"
  | "PROVIDER_UNAVAILABLE"
  | "INVALID_PROVIDER_RESULT"
  | "INTERNAL_ERROR";

type InternalJobStatus = "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED";

type ProviderResult = NormalizedExactRevision;

export interface AnalysisJob {
  _id: string;
  ownerAccountId: string;
  journalId: string;
  journalRevision: number;
  keyHash: string;
  fingerprint: string;
  status: InternalJobStatus;
  attemptCount: number;
  nextAttemptAt: Date;
  leaseOwner: string | null;
  leaseExpiresAt: Date | null;
  terminalReason: AnalysisTerminalReason | null;
  resultId: string | null;
  createdAt: Date;
  updatedAt: Date;
  completedAt: Date | null;
  route: AnalysisRoute | null;
}

export interface AnalysisResult {
  _id: string;
  analysisId: string;
  jobId: string;
  entryId: string;
  userId: string;
  journalRevision: number;
  workload: "EXACT_REVISION";
  servicePlan: "FREE" | "PLUS" | "PREMIUM";
  entitlementSource: "DEFAULT_FREE" | "DEMO" | "PAID";
  entitlementPolicyVersion: string;
  entitlementVersion: number;
  routingPolicyVersion: string;
  providerApprovalVersion: string;
  provider: "DETERMINISTIC_FAKE" | "GEMINI" | "OPENAI" | "BEDROCK";
  model: string;
  promptVersion: string;
  schemaVersion: 1;
  latencyMs: number;
  inputTokens: number | null;
  outputTokens: number | null;
  estimatedCostMicroUsd: number | null;
  result: ProviderResult;
  createdAt: Date;
}

export interface JournalSource {
  state: "CURRENT" | "STALE" | "DELETED" | "MISSING" | "UNAUTHORIZED";
  text?: string;
}

export interface AnalysisRepository {
  findByKey(
    ownerAccountId: string,
    keyHash: string,
  ): Promise<AnalysisJob | null>;
  create(job: AnalysisJob): Promise<AnalysisJob>;
  findOwned(ownerAccountId: string, jobId: string): Promise<AnalysisJob | null>;
  findResult(jobId: string): Promise<AnalysisResult | null>;
  /** `authorize` runs after the awaited read, immediately before decryption. */
  source(
    ownerAccountId: string,
    journalId: string,
    revision: number,
    authorize: () => Promise<boolean>,
  ): Promise<JournalSource>;
  claim(
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
    jobId?: string,
    activeJobIds?: readonly string[],
  ): Promise<AnalysisJob | null>;
  beginAttempt(
    jobId: string,
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
  ): Promise<AnalysisJob | null>;
  assignRoute(
    jobId: string,
    workerId: string,
    route: AnalysisRoute,
    now: Date,
  ): Promise<AnalysisJob | null>;
  requeue(jobId: string, workerId: string, now: Date): Promise<void>;
  fail(
    jobId: string,
    workerId: string,
    reason: AnalysisTerminalReason,
    now: Date,
  ): Promise<void>;
  succeed(
    job: AnalysisJob,
    workerId: string,
    result: AnalysisResult,
    now: Date,
  ): Promise<void>;
}

export interface AnalysisDependencies {
  repository?: AnalysisRepository;
  consentClient?: ConsentClient;
  entitlementClient?: EntitlementClient;
  router?: ModelRouter;
  provider?: ExactRevisionProvider;
}

export interface AnalysisRequest extends AuthenticatedRequest {
  readonly id?: string;
}
