import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import type { Server } from "node:http";
import test from "node:test";
import { exportSPKI, generateKeyPair, SignJWT } from "jose";
import request from "supertest";

import { createApplication } from "../application.js";
import { loadConfiguration } from "../configuration/configuration.js";
import { contextConsentClient } from "./consent.fixture.js";
import type {
  AnalysisJob,
  AnalysisRepository,
  AnalysisResult,
  JournalSource,
} from "./analysis.js";

// MB-1541: HTTP-level coverage for exact-revision analysis request and status.
class MemoryRepository implements AnalysisRepository {
  readonly jobs: AnalysisJob[] = [];
  sourceValue: JournalSource = { state: "CURRENT", text: "private reflection" };
  sourceReads = 0;

  findByKey(owner: string, keyHash: string) {
    return Promise.resolve(
      this.jobs.find(
        (job) => job.ownerAccountId === owner && job.keyHash === keyHash,
      ) ?? null,
    );
  }
  create(job: AnalysisJob) {
    this.jobs.push(job);
    return Promise.resolve(job);
  }
  findOwned(owner: string, jobId: string) {
    return Promise.resolve(
      this.jobs.find(
        (job) => job.ownerAccountId === owner && job._id === jobId,
      ) ?? null,
    );
  }
  findResult(): Promise<AnalysisResult | null> {
    return Promise.resolve(null);
  }
  source() {
    this.sourceReads += 1;
    return Promise.resolve(this.sourceValue);
  }
  // The background worker only polls; no test here leaves a claimable job.
  claim() {
    return Promise.resolve(null);
  }
  beginAttempt() {
    return Promise.resolve(null);
  }
  assignRoute() {
    return Promise.resolve(null);
  }
  requeue() {
    return Promise.resolve();
  }
  fail() {
    return Promise.resolve();
  }
  succeed() {
    return Promise.resolve();
  }
  deleteForJournal() {
    return Promise.resolve();
  }
}

const ownerId = "11111111-1111-4111-8111-111111111111";
const otherOwnerId = "22222222-2222-4222-8222-222222222222";
const journalId = "33333333-3333-4333-8333-333333333333";
const { privateKey, publicKey } = await generateKeyPair("RS256", {
  extractable: true,
});
const environment = {
  NODE_ENV: "test",
  CI: "true",
  IDENTITY_JWT_ISSUER: "https://identity.analysis-http.test",
  IDENTITY_JWT_AUDIENCE: "mentalbridge-api",
  IDENTITY_JWT_KEY_ID: "analysis-http-key",
  IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(publicKey),
  JOURNAL_AI_LOG_LEVEL: "silent",
};
const configuration = loadConfiguration(environment);
const jwt = (account = ownerId) =>
  new SignJWT({ roles: ["USER"] })
    .setProtectedHeader({ alg: "RS256", kid: environment.IDENTITY_JWT_KEY_ID })
    .setIssuer(environment.IDENTITY_JWT_ISSUER)
    .setAudience(environment.IDENTITY_JWT_AUDIENCE)
    .setSubject(account)
    .setIssuedAt()
    .setNotBefore("0s")
    .setExpirationTime("5m")
    .setJti(randomUUID())
    .sign(privateKey);

const withApp = async (
  run: (server: Server, repository: MemoryRepository) => Promise<void>,
) => {
  const repository = new MemoryRepository();
  const app = await createApplication(configuration, {
    readinessProbe: { check: () => Promise.resolve() },
    analysis: {
      repository,
      consentClient: contextConsentClient({
        check: () => Promise.resolve({ authorized: true, reason: "GRANTED" }),
      }),
    },
  });
  await app.init();
  try {
    const server = app.getHttpServer() as unknown as Server;
    await run(server, repository);
  } finally {
    await app.close();
  }
};

const assertProblem = (
  response: request.Response,
  status: number,
  title: string,
  code: string,
) => {
  assert.equal(response.status, status);
  assert.match(response.headers["content-type"] ?? "", /problem\+json/);
  const body = response.body as { title?: unknown; code?: unknown };
  assert.equal(body.title, title);
  assert.equal(body.code, code);
};

void test("MB-025 UTCID05 returns 404 for a missing or deleted journal revision without creating a job", async () => {
  await withApp(async (server, repository) => {
    const token = await jwt();
    for (const state of ["MISSING", "DELETED"] as const) {
      repository.sourceValue = { state };
      const response = await request(server)
        .post(`/api/v1/journals/${journalId}/revisions/1/analysis-jobs`)
        .set("authorization", `Bearer ${token}`)
        .set("idempotency-key", `analysis-http-${state.toLowerCase()}-key`);
      assertProblem(
        response,
        404,
        "Resource was not found",
        "RESOURCE_NOT_FOUND",
      );
    }
    assert.equal(repository.jobs.length, 0);
  });
});

void test("MB-025 UTCID06 rejects a 15-character Idempotency-Key with 400 before reading the journal", async () => {
  await withApp(async (server, repository) => {
    const response = await request(server)
      .post(`/api/v1/journals/${journalId}/revisions/1/analysis-jobs`)
      .set("authorization", `Bearer ${await jwt()}`)
      .set("idempotency-key", "k".repeat(15));
    assertProblem(
      response,
      400,
      "Request validation failed",
      "VALIDATION_FAILED",
    );
    assert.equal(repository.sourceReads, 0);
    assert.equal(repository.jobs.length, 0);
  });
});

void test("MB-026 UTCID03 returns an owned FAILED job with its terminal reason and no result", async () => {
  await withApp(async (server, repository) => {
    const now = new Date("2026-09-16T08:00:00.000Z");
    const jobId = "55555555-5555-4555-8555-555555555555";
    repository.jobs.push({
      _id: jobId,
      ownerAccountId: ownerId,
      journalId,
      journalRevision: 2,
      keyHash: "a".repeat(43),
      fingerprint: "b".repeat(43),
      status: "FAILED",
      attemptCount: 2,
      nextAttemptAt: now,
      leaseOwner: null,
      leaseExpiresAt: null,
      terminalReason: "PROVIDER_UNAVAILABLE",
      resultId: null,
      createdAt: now,
      updatedAt: now,
      completedAt: now,
      route: null,
    });
    const response = await request(server)
      .get(`/api/v1/analysis-jobs/${jobId}`)
      .set("authorization", `Bearer ${await jwt()}`)
      .expect(200);
    const body = response.body as Record<string, unknown>;
    assert.equal(body.jobId, jobId);
    assert.equal(body.status, "FAILED");
    assert.equal(body.terminalReason, "PROVIDER_UNAVAILABLE");
    assert.equal(body.result, null);
    assert.equal(body.journalRevision, 2);
    assert.equal(body.completedAt, now.toISOString());
    await request(server)
      .get(`/api/v1/analysis-jobs/${jobId}`)
      .set("authorization", `Bearer ${await jwt(otherOwnerId)}`)
      .expect(404);
  });
});
