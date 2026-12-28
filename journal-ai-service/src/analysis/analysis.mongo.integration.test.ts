import {
  aiConsentAuthorizationsFixture,
  pausedRead,
} from "./consent.fixture.js";
import assert from "node:assert/strict";
import test from "node:test";
import type { Server } from "node:http";
import { createRequire } from "node:module";
import { exportSPKI, generateKeyPair, SignJWT } from "jose";
import { MongoClient } from "mongodb";
import { MongoMemoryReplSet } from "mongodb-memory-server";
import request from "supertest";

import { createApplication } from "../application.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import {
  RoutedExactRevisionProvider,
  type ExactRevisionProvider,
} from "../llm-providers/llm-providers.js";
import type { ConsentClient } from "./analysis.js";

const require = createRequire(import.meta.url);
const migrations = [
  require("../../migrations/001_journal_entries_baseline.cjs"),
  require("../../migrations/002_journal_mutation_commands.cjs"),
  require("../../migrations/003_journal_replay_snapshots_and_cursor_index.cjs"),
  require("../../migrations/004_journal_revision_mood.cjs"),
  require("../../migrations/005_exact_revision_analysis.cjs"),
  require("../../migrations/006_daily_emotion_check_ins.cjs"),
  require("../../migrations/007_entitlement_aware_model_routing.cjs"),
  require("../../migrations/008_ai_benchmark_metadata.cjs"),
] as { up(database: unknown): Promise<void> }[];

void test("runs the owner HTTP flow against migrated MongoDB", async () => {
  const mongo = await MongoMemoryReplSet.create({ replSet: { count: 1 } });
  const client = new MongoClient(mongo.getUri());
  const databaseName = "analysis_mb367_integration";
  const database = client.db(databaseName);
  for (const migration of migrations) await migration.up(database);

  const { privateKey, publicKey } = await generateKeyPair("RS256", {
    extractable: true,
  });
  const configuration: ServiceConfiguration = {
    NODE_ENV: "test",
    PORT: 3000,
    LOG_LEVEL: "silent",
    SERVICE_NAME: "journal-ai-service",
    MONGODB_URI: mongo.getUri(),
    MONGODB_DATABASE: databaseName,
    MONGODB_CONNECTION_TIMEOUT_MS: 2_000,
    JOURNAL_ENCRYPTION_KEY: Buffer.alloc(32, 21),
    JOURNAL_ENCRYPTION_KEY_ID: "single-key",
    JOURNAL_IDEMPOTENCY_HMAC_KEY: Buffer.alloc(32, 22),
    IDENTITY_JWT_ISSUER: "https://identity.test.mentalbridge",
    IDENTITY_JWT_AUDIENCE: "mentalbridge-api",
    IDENTITY_JWT_KEY_ID: "analysis-integration-key",
    IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(publicKey),
    CARE_BASE_URL: "http://localhost:8081",
    CONTENT_BASE_URL: "http://localhost:3003",
    CONTENT_TIMEOUT_MS: 2_000,
    CARE_TIMEOUT_MS: 100,
    CONSULTATION_BASE_URL: "http://localhost:8082",
    CONSULTATION_TIMEOUT_MS: 100,
    REMINDER_SERVICE_TOKEN: null,
    SUPPORT_PLAN_CARE_SERVICE_TOKEN: null,
    PROVIDER_MODE: "DETERMINISTIC_FAKE",
    ROUTING_POLICY_VERSION: "exact-revision-routing-v1",
    PROVIDER_APPROVAL_VERSION: null,
    FREE_PLUS_ROUTE: null,
    PREMIUM_ROUTE: null,
    GEMINI_BASE_URL: "https://generativelanguage.googleapis.com",
    GEMINI_API_KEY: null,
    OPENAI_BASE_URL: "https://api.openai.com",
    OPENAI_API_KEY: null,
    BEDROCK_REGION: "ap-southeast-1",
    BEDROCK_API_KEY: null,
    PROVIDER_TIMEOUT_MS: 30_000,
    BEDROCK_SCHEMA_WARMUP_TIMEOUT_MS: 300_000,
    BENCHMARK_ENABLED: false,
    BENCHMARK_DATASET_PATH:
      "benchmarks/datasets/exact-revision-synthetic-v1.json",
    BENCHMARK_GEMINI_ROUTE: null,
    BENCHMARK_OPENAI_ROUTE: null,
    BENCHMARK_BEDROCK_ROUTE: null,
    ANALYSIS_POLL_INTERVAL_MS: 25,
    ANALYSIS_LEASE_MS: 35_000,
    CHAT_RETENTION_DAYS: 90,
    CHAT_FREE_DAILY_ANSWERS: 5,
    CHAT_PLUS_DAILY_ANSWERS: 30,
    CHAT_PREMIUM_FAIR_USE_DAILY_ANSWERS: 200,
    CHAT_RATE_LIMIT_PER_MINUTE: 10,
    CHAT_FREE_DAILY_TOKEN_BUDGET: 100_000,
    CHAT_PLUS_DAILY_TOKEN_BUDGET: 250_000,
    CHAT_PREMIUM_DAILY_TOKEN_BUDGET: 600_000,
    CHAT_DEFAULT_TIMEZONE: "Asia/Ho_Chi_Minh",
    CHAT_ROUTING_POLICY_VERSION: "companion-chat-routing-v1",
  };
  const tokenFor = (subject: string) =>
    new SignJWT({ roles: ["USER"] })
      .setProtectedHeader({
        alg: "RS256",
        kid: configuration.IDENTITY_JWT_KEY_ID,
      })
      .setIssuer(configuration.IDENTITY_JWT_ISSUER)
      .setAudience(configuration.IDENTITY_JWT_AUDIENCE)
      .setSubject(subject)
      .setIssuedAt()
      .setNotBefore("0s")
      .setExpirationTime("5m")
      .setJti(`analysis-${subject}`)
      .sign(privateKey);
  const ownerId = "11111111-1111-4111-8111-111111111111";
  const otherId = "22222222-2222-4222-8222-222222222222";
  const [ownerToken, otherToken] = await Promise.all([
    tokenFor(ownerId),
    tokenFor(otherId),
  ]);
  let contextGranted = true;
  const forwardedTokens: string[] = [];
  const consent: ConsentClient = {
    snapshot: async function (bearer, correlationId) {
      return aiConsentAuthorizationsFixture(
        await this.check(bearer, correlationId),
      );
    },
    check: (bearer) => {
      forwardedTokens.push(bearer);
      return Promise.resolve(
        contextGranted
          ? { authorized: true, reason: "GRANTED" }
          : { authorized: false, reason: "MISSING" },
      );
    },
  };
  const routed = new RoutedExactRevisionProvider(configuration);
  let paused: ReturnType<typeof pausedRead> | undefined;
  const provider: ExactRevisionProvider = {
    analyze: async (text, route) => {
      await paused?.wait();
      return routed.analyze(text, route);
    },
  };
  const app = await createApplication(configuration, {
    readinessProbe: { check: () => Promise.resolve() },
    analysis: {
      provider,
      consentClient: consent,
      entitlementClient: {
        current: () =>
          Promise.resolve({
            packageCode: "FREE" as const,
            source: "DEFAULT_FREE" as const,
            policyVersion: "service-entitlement-v1",
            version: 0,
          }),
      },
    },
  });
  await app.init();
  const server = app.getHttpServer() as unknown as Server;

  try {
    const created = await request(server)
      .post("/api/v1/journals")
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-create-001")
      .send({
        clientEntryId: "33333333-3333-4333-8333-333333333333",
        occurredAt: "2026-09-16T08:00:00.000Z",
        content: { text: "synthetic exact revision for analysis" },
        mood: "OKAY",
      })
      .expect(201);
    const journalId = String((created.body as { id: unknown }).id);
    contextGranted = false;
    const denied = await request(server)
      .post(`/api/v1/journals/${journalId}/revisions/1/analysis-jobs`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-missing-l2-0001")
      .expect(409);
    assert.equal(
      (denied.body as { code: string }).code,
      "AI_CONTEXT_CONSENT_REQUIRED",
    );
    assert.equal(
      await database.collection("analysis_jobs").countDocuments(),
      0,
    );
    contextGranted = true;
    const accepted = await request(server)
      .post(`/api/v1/journals/${journalId}/revisions/1/analysis-jobs`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-job-command-0001")
      .expect(202);
    const jobId = String((accepted.body as { jobId: unknown }).jobId);
    assert.equal((accepted.body as { status: unknown }).status, "RUNNING");

    const duplicate = await request(server)
      .post(`/api/v1/journals/${journalId}/revisions/1/analysis-jobs`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-job-command-0001")
      .expect(202);
    assert.equal((duplicate.body as { jobId: unknown }).jobId, jobId);

    let completed: request.Response | undefined;
    for (let attempt = 0; attempt < 100; attempt += 1) {
      const response = await request(server)
        .get(`/api/v1/analysis-jobs/${jobId}`)
        .set("Authorization", `Bearer ${ownerToken}`)
        .expect(200);
      if ((response.body as { status?: unknown }).status === "SUCCEEDED") {
        completed = response;
        break;
      }
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
    assert.ok(completed);
    assert.equal(
      (completed.body as { result?: { provider?: unknown } }).result?.provider,
      "DETERMINISTIC_FAKE",
    );
    const analysisState = async (id: string) => {
      const response = await request(server)
        .get(`/api/v1/journals/${id}`)
        .set("Authorization", `Bearer ${ownerToken}`)
        .expect(200);
      return (response.body as { analysisState: string }).analysisState;
    };
    assert.equal(await analysisState(journalId), "current");
    // denied 1; accepted 2 (pre-read + post-read); worker 3 (pre-read, post-read, pre-provider); replay 0-1.
    assert.ok(forwardedTokens.length >= 6 && forwardedTokens.length <= 7);
    assert.ok(forwardedTokens.every((token) => token === ownerToken));
    await request(server)
      .get(`/api/v1/analysis-jobs/${jobId}`)
      .set("Authorization", `Bearer ${otherToken}`)
      .expect(404);

    const storedJob = await database
      .collection<{ _id: string; attemptCount: number }>("analysis_jobs")
      .findOne({ _id: jobId });
    const storedResult = await database
      .collection("journal_analysis_results")
      .findOne({ jobId });
    assert.ok(storedJob);
    assert.equal(storedJob.attemptCount, 1);
    assert.ok(storedResult);
    const persisted = JSON.stringify({ storedJob, storedResult });
    assert.equal(persisted.includes(ownerToken), false);
    assert.equal(persisted.includes("rawResponse"), false);
    assert.equal(persisted.includes("reasoning"), false);

    await request(server)
      .delete(`/api/v1/journals/${journalId}`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-delete-01")
      .expect(200);
    assert.equal(
      await database
        .collection<{ _id: string }>("analysis_jobs")
        .countDocuments({ _id: jobId }),
      0,
    );
    assert.equal(
      await database
        .collection("journal_analysis_results")
        .countDocuments({ jobId }),
      0,
    );

    const interrupted = await request(server)
      .post("/api/v1/journals")
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-create-002")
      .send({
        clientEntryId: "44444444-4444-4444-8444-444444444444",
        occurredAt: "2026-09-17T08:00:00.000Z",
        content: { text: "synthetic entry deleted during analysis" },
        mood: "OKAY",
      })
      .expect(201);
    const interruptedId = String((interrupted.body as { id: unknown }).id);
    paused = pausedRead();
    await request(server)
      .post(`/api/v1/journals/${interruptedId}/revisions/1/analysis-jobs`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-job-command-0002")
      .expect(202);
    await paused.started;
    await request(server)
      .delete(`/api/v1/journals/${interruptedId}`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-delete-02")
      .expect(200);
    paused.resume();
    paused = undefined;
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.equal(
      await database
        .collection("journal_analysis_results")
        .countDocuments({ entryId: interruptedId }),
      0,
    );

    const moved = await request(server)
      .post("/api/v1/journals")
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-create-003")
      .send({
        clientEntryId: "55555555-5555-4555-8555-555555555555",
        occurredAt: "2026-09-18T08:00:00.000Z",
        content: { text: "synthetic entry edited during analysis" },
        mood: "OKAY",
      })
      .expect(201);
    const movedId = String((moved.body as { id: unknown }).id);
    paused = pausedRead();
    await request(server)
      .post(`/api/v1/journals/${movedId}/revisions/1/analysis-jobs`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-job-command-0003")
      .expect(202);
    await paused.started;
    await request(server)
      .patch(`/api/v1/journals/${movedId}`)
      .set("Authorization", `Bearer ${ownerToken}`)
      .set("Idempotency-Key", "analysis-journal-revise-01")
      .set("If-Match-Revision", "1")
      .send({ content: { text: "synthetic edited entry" } })
      .expect(200);
    paused.resume();
    paused = undefined;
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.equal(
      await database
        .collection("journal_analysis_results")
        .countDocuments({ entryId: movedId }),
      1,
    );
    assert.equal(await analysisState(movedId), "not_requested");
  } finally {
    await app.close();
    await client.close();
    await mongo.stop();
  }
});
