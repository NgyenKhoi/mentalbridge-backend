import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import type { Server } from "node:http";
import test from "node:test";
import { exportSPKI, generateKeyPair, SignJWT } from "jose";
import request from "supertest";

import { contextConsentClient } from "../analysis/consent.fixture.js";
import { createApplication } from "../application.js";
import { loadConfiguration } from "../configuration/configuration.js";
import type {
  LongitudinalProvider,
  ProviderAnalysis,
} from "../llm-providers/llm-providers.js";
import type {
  EntitlementDecision,
  LongitudinalAnalysisRoute,
} from "../model-routing/model-routing.js";
import type {
  LongitudinalAnalysisJob,
  LongitudinalAnalysisRepository,
  LongitudinalAnalysisResult,
  LongitudinalSourceLoad,
  LongitudinalSourceRevision,
  LongitudinalTerminalReason,
} from "./longitudinal-analysis.types.js";

// MB-1541: HTTP-level coverage for longitudinal request validation and coverage.
class MemoryRepository implements LongitudinalAnalysisRepository {
  readonly jobs: LongitudinalAnalysisJob[] = [];
  readonly results: LongitudinalAnalysisResult[] = [];
  readonly selections: Parameters<
    LongitudinalAnalysisRepository["selectSources"]
  >[] = [];
  selectedSources: LongitudinalSourceRevision[] = [];
  sourceLoad: LongitudinalSourceLoad = { state: "CURRENT", sources: [] };

  findByKey(ownerAccountId: string, keyHash: string) {
    return Promise.resolve(
      this.jobs.find(
        (job) =>
          job.ownerAccountId === ownerAccountId && job.keyHash === keyHash,
      ) ?? null,
    );
  }
  create(job: LongitudinalAnalysisJob) {
    this.jobs.push(job);
    return Promise.resolve(job);
  }
  findOwned(ownerAccountId: string, jobId: string) {
    return Promise.resolve(
      this.jobs.find(
        (job) => job.ownerAccountId === ownerAccountId && job._id === jobId,
      ) ?? null,
    );
  }
  findResult(jobId: string) {
    return Promise.resolve(
      this.results.find((result) => result.jobId === jobId) ?? null,
    );
  }
  findResultByAnalysisId(ownerAccountId: string, analysisId: string) {
    return Promise.resolve(
      this.results.find(
        (result) =>
          result.userId === ownerAccountId && result.analysisId === analysisId,
      ) ?? null,
    );
  }
  selectSources(
    ...selection: Parameters<LongitudinalAnalysisRepository["selectSources"]>
  ) {
    this.selections.push(selection);
    return Promise.resolve(this.selectedSources);
  }
  loadSources() {
    return Promise.resolve(this.sourceLoad);
  }
  claim(workerId: string, now: Date, leaseExpiresAt: Date, jobId?: string) {
    const job = this.jobs.find(
      (candidate) =>
        (!jobId || candidate._id === jobId) &&
        ((candidate.status === "QUEUED" && candidate.nextAttemptAt <= now) ||
          (candidate.status === "RUNNING" &&
            candidate.leaseExpiresAt !== null &&
            candidate.leaseExpiresAt <= now)),
    );
    if (!job) return Promise.resolve(null);
    job.status = "RUNNING";
    job.leaseOwner = workerId;
    job.leaseExpiresAt = leaseExpiresAt;
    job.updatedAt = now;
    return Promise.resolve(job);
  }
  beginAttempt(jobId: string, workerId: string, now: Date) {
    const job = this.ownedLease(jobId, workerId);
    if (job.attemptCount >= 2) return Promise.resolve(null);
    job.attemptCount += 1;
    job.updatedAt = now;
    return Promise.resolve(job);
  }
  assignRoute(
    jobId: string,
    workerId: string,
    route: LongitudinalAnalysisRoute,
    now: Date,
  ) {
    const job = this.ownedLease(jobId, workerId);
    if (job.route) return Promise.resolve(null);
    job.route = route;
    job.updatedAt = now;
    return Promise.resolve(job);
  }
  requeue(jobId: string, workerId: string, now: Date) {
    const job = this.ownedLease(jobId, workerId);
    job.status = "QUEUED";
    job.nextAttemptAt = now;
    job.leaseOwner = null;
    job.leaseExpiresAt = null;
    job.updatedAt = now;
    return Promise.resolve();
  }
  fail(
    jobId: string,
    workerId: string,
    reason: LongitudinalTerminalReason,
    now: Date,
  ) {
    const job = this.ownedLease(jobId, workerId);
    job.status = "FAILED";
    job.terminalReason = reason;
    job.completedAt = now;
    job.updatedAt = now;
    job.leaseOwner = null;
    job.leaseExpiresAt = null;
    return Promise.resolve();
  }
  succeed(
    job: LongitudinalAnalysisJob,
    workerId: string,
    result: LongitudinalAnalysisResult,
    now: Date,
  ) {
    this.ownedLease(job._id, workerId);
    this.results.push(result);
    job.status = "SUCCEEDED";
    job.resultId = result.analysisId;
    job.completedAt = now;
    job.updatedAt = now;
    job.leaseOwner = null;
    job.leaseExpiresAt = null;
    return Promise.resolve();
  }
  private ownedLease(jobId: string, workerId: string) {
    const job = this.jobs.find(
      (candidate) =>
        candidate._id === jobId && candidate.leaseOwner === workerId,
    );
    if (!job) throw new Error("Lease not owned");
    return job;
  }
}

const providerOutput = {
  contextSignals: ["STUDY_PRESSURE"],
  emotionIndicators: ["ANXIETY"],
  recurringThemes: ["ACADEMIC_WORKLOAD"],
  changesComparedWithPreviousPeriod: [
    { signal: "STUDY_PRESSURE", direction: "LESS_FREQUENT" },
  ],
  preferences: ["SHORT_GUIDED_ACTIVITY"],
  barriers: ["LOW_ENERGY"],
  helpfulPatterns: ["GROUNDING"],
};
const provider: LongitudinalProvider = {
  analyze: (): Promise<ProviderAnalysis> =>
    Promise.resolve({
      output: providerOutput,
      latencyMs: 2,
      usage: { inputTokens: 20, outputTokens: 10, estimatedCostMicroUsd: 3 },
    }),
};
const freeEntitlement: EntitlementDecision = {
  packageCode: "FREE",
  source: "DEFAULT_FREE",
  policyVersion: "service-entitlement-v1",
  version: 0,
};

const ownerId = "11111111-1111-4111-8111-111111111111";
const DAY_MS = 24 * 60 * 60 * 1_000;
const { privateKey, publicKey } = await generateKeyPair("RS256", {
  extractable: true,
});
const environment = {
  NODE_ENV: "test",
  CI: "true",
  IDENTITY_JWT_ISSUER: "https://identity.longitudinal-http.test",
  IDENTITY_JWT_AUDIENCE: "mentalbridge-api",
  IDENTITY_JWT_KEY_ID: "longitudinal-http-key",
  IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(publicKey),
  JOURNAL_AI_LOG_LEVEL: "silent",
};
const configuration = loadConfiguration(environment);
const jwt = () =>
  new SignJWT({ roles: ["USER"] })
    .setProtectedHeader({ alg: "RS256", kid: environment.IDENTITY_JWT_KEY_ID })
    .setIssuer(environment.IDENTITY_JWT_ISSUER)
    .setAudience(environment.IDENTITY_JWT_AUDIENCE)
    .setSubject(ownerId)
    .setIssuedAt()
    .setNotBefore("0s")
    .setExpirationTime("5m")
    .setJti(randomUUID())
    .sign(privateKey);

/** Two adjacent equal periods; the current one ends `endOffsetDays` from now. */
const periods = (days: number, endOffsetDays = -1) => {
  const currentEnd = new Date(Date.now() + endOffsetDays * DAY_MS);
  const currentStart = new Date(currentEnd.getTime() - days * DAY_MS);
  const previousStart = new Date(currentStart.getTime() - days * DAY_MS);
  return {
    previousPeriod: {
      startAt: previousStart.toISOString(),
      endAt: currentStart.toISOString(),
    },
    currentPeriod: {
      startAt: currentStart.toISOString(),
      endAt: currentEnd.toISOString(),
    },
  };
};

const sources = (previousCount: number, currentCount: number) =>
  Array.from(
    { length: previousCount + currentCount },
    (_, index): LongitudinalSourceRevision => ({
      journalId: `33333333-3333-4333-8333-${String(index + 1).padStart(12, "0")}`,
      journalRevision: 1,
      period: index < previousCount ? "PREVIOUS" : "CURRENT",
      occurredAt: new Date(Date.now() - (index + 2) * DAY_MS),
    }),
  );

const withApp = async (
  run: (
    server: Server,
    repository: MemoryRepository,
    token: string,
  ) => Promise<void>,
) => {
  const repository = new MemoryRepository();
  const app = await createApplication(configuration, {
    readinessProbe: { check: () => Promise.resolve() },
    longitudinalAnalysis: {
      repository,
      consentClient: contextConsentClient({
        check: () => Promise.resolve({ authorized: true, reason: "GRANTED" }),
      }),
      entitlementClient: { current: () => Promise.resolve(freeEntitlement) },
      router: {
        route: (entitlement) => ({
          workload: "LONGITUDINAL",
          servicePlan: entitlement.packageCode,
          entitlementSource: entitlement.source,
          entitlementPolicyVersion: entitlement.policyVersion,
          entitlementVersion: entitlement.version,
          routingPolicyVersion: "exact-revision-routing-v1",
          providerApprovalVersion: "local-deterministic-v1",
          provider: "DETERMINISTIC_FAKE",
          model: "deterministic-reflection-v1",
          promptVersion: "longitudinal-v2",
          inputCostMicroUsdPerMillionTokens: 0,
          outputCostMicroUsdPerMillionTokens: 0,
        }),
      },
      provider,
    },
  });
  await app.init();
  try {
    const server = app.getHttpServer() as unknown as Server;
    await run(server, repository, await jwt());
  } finally {
    await app.close();
  }
};

const post = (server: Server, token: string, key: string, body: object) =>
  request(server)
    .post("/api/v1/longitudinal-analysis-jobs")
    .set("authorization", `Bearer ${token}`)
    .set("idempotency-key", key)
    .send(body);

const assertValidationProblem = (response: request.Response) => {
  assert.equal(response.status, 400);
  const body = response.body as { title?: unknown; code?: unknown };
  assert.equal(body.title, "Request validation failed");
  assert.equal(body.code, "VALIDATION_FAILED");
};

interface JobBody {
  jobId: string;
  status: string;
  dataCoverage: {
    previousPeriodJournalEntryCount: number;
    currentPeriodJournalEntryCount: number;
    sufficientForComparison: boolean;
  };
  result: {
    changesComparedWithPreviousPeriod: { signal: string; direction: string }[];
  } | null;
}

const completedJob = async (server: Server, token: string, jobId: string) => {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    const response = await request(server)
      .get(`/api/v1/longitudinal-analysis-jobs/${jobId}`)
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const body = response.body as JobBody;
    if (body.status !== "RUNNING") return body;
    await new Promise((resolve) => setTimeout(resolve, 5));
  }
  throw new Error("Longitudinal analysis did not reach a terminal state");
};

void test("MB-031 UTCID02 accepts two matched 31-day periods and selects only those bounds", async () => {
  await withApp(async (server, repository, token) => {
    repository.selectedSources = sources(3, 3);
    const body = {
      ...periods(31),
      excludedJournalIds: [
        "44444444-4444-4444-8444-000000000001",
        "44444444-4444-4444-8444-000000000002",
      ],
    };
    const response = await post(
      server,
      token,
      "longitudinal-http-accepted-01",
      body,
    ).expect(202);
    const job = response.body as JobBody;
    assert.equal(
      response.headers.location,
      `/api/v1/longitudinal-analysis-jobs/${job.jobId}`,
    );
    assert.equal(job.status, "RUNNING");
    assert.equal(repository.selections.length, 1);
    const selection = repository.selections[0];
    assert.ok(selection);
    const [owner, previous, current, excluded] = selection;
    assert.equal(owner, ownerId);
    assert.equal(previous.startAt.toISOString(), body.previousPeriod.startAt);
    assert.equal(previous.endAt.toISOString(), body.previousPeriod.endAt);
    assert.equal(current.startAt.toISOString(), body.currentPeriod.startAt);
    assert.equal(current.endAt.toISOString(), body.currentPeriod.endAt);
    assert.deepEqual(excluded, body.excludedJournalIds);
    assert.equal(
      (await completedJob(server, token, job.jobId)).status,
      "SUCCEEDED",
    );
  });
});

void test("MB-031 UTCID04 rejects periods with different durations or overlap with 400", async () => {
  await withApp(async (server, repository, token) => {
    const unequal = periods(10);
    unequal.previousPeriod.startAt = new Date(
      new Date(unequal.previousPeriod.startAt).getTime() + DAY_MS,
    ).toISOString();
    const overlapping = periods(10);
    overlapping.previousPeriod = {
      startAt: new Date(
        new Date(overlapping.previousPeriod.startAt).getTime() + DAY_MS,
      ).toISOString(),
      endAt: new Date(
        new Date(overlapping.previousPeriod.endAt).getTime() + DAY_MS,
      ).toISOString(),
    };
    for (const [key, body] of [
      ["longitudinal-http-unequal-01", unequal],
      ["longitudinal-http-overlap-01", overlapping],
    ] as const)
      assertValidationProblem(await post(server, token, key, body));
    assert.equal(repository.selections.length, 0);
    assert.equal(repository.jobs.length, 0);
  });
});

void test("MB-031 UTCID05 rejects a current period that ends in the future with 400", async () => {
  await withApp(async (server, repository, token) => {
    assertValidationProblem(
      await post(server, token, "longitudinal-http-future-01", periods(10, 1)),
    );
    assert.equal(repository.jobs.length, 0);
  });
});

void test("MB-031 UTCID06 rejects duplicate excludedJournalIds with 400", async () => {
  await withApp(async (server, repository, token) => {
    const duplicate = "44444444-4444-4444-8444-000000000001";
    assertValidationProblem(
      await post(server, token, "longitudinal-http-duplicate-01", {
        ...periods(10),
        excludedJournalIds: [duplicate, duplicate],
      }),
    );
    assert.equal(repository.selections.length, 0);
    assert.equal(repository.jobs.length, 0);
  });
});

void test("MB-032 UTCID02 reports 3 previous and 6 current entries as sufficient coverage without a recovery verdict", async () => {
  await withApp(async (server, repository, token) => {
    repository.selectedSources = sources(3, 6);
    const accepted = await post(
      server,
      token,
      "longitudinal-http-coverage-01",
      periods(14),
    ).expect(202);
    const job = await completedJob(
      server,
      token,
      (accepted.body as JobBody).jobId,
    );
    assert.equal(job.status, "SUCCEEDED");
    assert.deepEqual(job.dataCoverage, {
      previousPeriodJournalEntryCount: 3,
      currentPeriodJournalEntryCount: 6,
      sufficientForComparison: true,
    });
    assert.deepEqual(
      job.result?.changesComparedWithPreviousPeriod,
      providerOutput.changesComparedWithPreviousPeriod,
    );
    const serialized = JSON.stringify(job).toLowerCase();
    for (const verdict of ["recovered", "improvementscore", "diagnosis"])
      assert.equal(serialized.includes(verdict), false);
  });
});

void test("MB-032 UTCID05 returns INSUFFICIENT_DATA coverage when neither period has journal entries", async () => {
  await withApp(async (server, repository, token) => {
    repository.selectedSources = [];
    const accepted = await post(
      server,
      token,
      "longitudinal-http-empty-0001",
      periods(14),
    ).expect(202);
    const job = await completedJob(
      server,
      token,
      (accepted.body as JobBody).jobId,
    );
    assert.equal(job.status, "SUCCEEDED");
    assert.deepEqual(job.dataCoverage, {
      previousPeriodJournalEntryCount: 0,
      currentPeriodJournalEntryCount: 0,
      sufficientForComparison: false,
    });
    assert.deepEqual(job.result?.changesComparedWithPreviousPeriod, [
      { signal: "AVAILABLE_JOURNAL_COVERAGE", direction: "INSUFFICIENT_DATA" },
    ]);
  });
});
