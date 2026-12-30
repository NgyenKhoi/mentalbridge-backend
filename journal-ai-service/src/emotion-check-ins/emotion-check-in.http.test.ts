import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import type { Server } from "node:http";
import test from "node:test";
import { ConflictException } from "@nestjs/common";
import { exportSPKI, generateKeyPair, SignJWT } from "jose";
import request from "supertest";

import { contextConsentClient } from "../analysis/consent.fixture.js";
import { createApplication } from "../application.js";
import { loadConfiguration } from "../configuration/configuration.js";
import { EmotionCheckInCrypto } from "./emotion-check-in.crypto.js";
import type {
  CheckInCommand,
  CheckInRevision,
  EmotionCheckInDocument,
  EmotionCheckInRepository,
} from "./emotion-check-in.types.js";

// MB-1541: HTTP-level status/problem coverage for the emotion check-in routes.
class MemoryRepository implements EmotionCheckInRepository {
  readonly documents: EmotionCheckInDocument[] = [];

  create(value: EmotionCheckInDocument) {
    // Mirrors the Mongo store: its unique (ownerAccountId, localDate) index
    // fails with code 11000, which the store maps to ConflictException.
    if (
      this.documents.some(
        (candidate) =>
          candidate.ownerAccountId === value.ownerAccountId &&
          candidate.localDate === value.localDate,
      )
    )
      return Promise.reject(new ConflictException());
    this.documents.push(value);
    return Promise.resolve(value);
  }

  find(ownerAccountId: string, localDate: string) {
    return Promise.resolve(
      this.documents.find(
        (candidate) =>
          candidate.ownerAccountId === ownerAccountId &&
          candidate.localDate === localDate,
      ) ?? null,
    );
  }

  findByCommand(ownerAccountId: string, keyHash: string) {
    return Promise.resolve(
      this.documents.find(
        (candidate) =>
          candidate.ownerAccountId === ownerAccountId &&
          candidate.commands.some((command) => command.keyHash === keyHash),
      ) ?? null,
    );
  }

  list(ownerAccountId: string, limit: number, before?: string) {
    const rows = this.documents
      .filter(
        (candidate) =>
          candidate.ownerAccountId === ownerAccountId &&
          !candidate.deleted &&
          (!before || candidate.localDate < before),
      )
      .sort((left, right) => right.localDate.localeCompare(left.localDate));
    return Promise.resolve({
      rows: rows.slice(0, limit),
      hasMore: rows.length > limit,
    });
  }

  progressSnapshot() {
    return Promise.resolve({ dates: [], rows: [] });
  }

  update(
    ownerAccountId: string,
    localDate: string,
    expectedRevision: number,
    revision: CheckInRevision,
    command: CheckInCommand,
  ) {
    const document = this.documents.find(
      (candidate) =>
        candidate.ownerAccountId === ownerAccountId &&
        candidate.localDate === localDate &&
        !candidate.deleted &&
        candidate.currentRevision === expectedRevision,
    );
    if (!document) return Promise.resolve(null);
    document.currentRevision += 1;
    document.revisions.push(revision);
    document.commands.push(command);
    return Promise.resolve(document);
  }

  tombstone(
    ownerAccountId: string,
    localDate: string,
    deletedAt: Date,
    purgeAfter: Date,
    command: CheckInCommand,
  ) {
    const document = this.documents.find(
      (candidate) =>
        candidate.ownerAccountId === ownerAccountId &&
        candidate.localDate === localDate &&
        !candidate.deleted,
    );
    if (!document) return Promise.resolve(null);
    document.deleted = true;
    document.deletedAt = deletedAt;
    document.purgeAfter = purgeAfter;
    document.revisions = [];
    document.commands.push(command);
    return Promise.resolve(document);
  }
}

const ownerId = "11111111-1111-4111-8111-111111111111";
const otherOwnerId = "22222222-2222-4222-8222-222222222222";
// 2026-09-17 00:30 in Asia/Ho_Chi_Minh.
const now = new Date("2026-09-16T17:30:00.000Z");
const today = "2026-09-17";
const { privateKey, publicKey } = await generateKeyPair("RS256", {
  extractable: true,
});
const environment = {
  NODE_ENV: "test",
  CI: "true",
  IDENTITY_JWT_ISSUER: "https://identity.emotion-http.test",
  IDENTITY_JWT_AUDIENCE: "mentalbridge-api",
  IDENTITY_JWT_KEY_ID: "emotion-http-key",
  IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(publicKey),
  JOURNAL_AI_LOG_LEVEL: "silent",
};
const configuration = loadConfiguration(environment);
const crypto = new EmotionCheckInCrypto(configuration);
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
const createBody = {
  localDate: today,
  timezone: "Asia/Ho_Chi_Minh",
  emotion: "GOOD",
  intensity: 4,
  factors: ["sleep"],
  note: "A synthetic private note",
};

const seed = (
  repository: MemoryRepository,
  localDate: string,
  ownerAccountId = ownerId,
) => {
  const recordedAt = new Date(`${localDate}T08:00:00.000Z`);
  repository.documents.push({
    _id: randomUUID(),
    ownerAccountId,
    localDate,
    timezone: "Asia/Ho_Chi_Minh",
    currentRevision: 1,
    revisions: [
      {
        revision: 1,
        recordedAt,
        payload: crypto.encrypt(ownerAccountId, localDate, 1, {
          emotion: "OKAY",
          intensity: 3,
          factors: [],
          note: null,
        }),
      },
    ],
    commands: [],
    createdAt: recordedAt,
    updatedAt: recordedAt,
    deleted: false,
    deletedAt: null,
    purgeAfter: null,
  });
};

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
    emotionCheckIns: {
      repository,
      clock: { now: () => new Date(now) },
      consentClient: contextConsentClient({
        check: () =>
          Promise.resolve({
            authorized: true,
            reason: "GRANTED",
            policyVersion: "ai-context-processing-capstone-v1",
            decidedAt: "2026-09-16T09:00:00.000Z",
          }),
      }),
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

const problem = (status: number, title: string, code: string) => ({
  status,
  title,
  code,
});
const assertProblem = (
  response: request.Response,
  expected: ReturnType<typeof problem>,
) => {
  assert.equal(response.status, expected.status);
  assert.match(response.headers["content-type"] ?? "", /problem\+json/);
  const body = response.body as { title?: unknown; code?: unknown };
  assert.equal(body.title, expected.title);
  assert.equal(body.code, expected.code);
};
const validation = problem(
  400,
  "Request validation failed",
  "VALIDATION_FAILED",
);
const notFound = problem(404, "Resource was not found", "RESOURCE_NOT_FOUND");
const unauthenticated = problem(
  401,
  "Authentication is required",
  "AUTHENTICATION_REQUIRED",
);

void test("MB-089 UTCID03 rejects a second check-in for the same local date with 409", async () => {
  await withApp(async (server, repository, token) => {
    await request(server)
      .post("/api/v1/emotion-check-ins")
      .set("authorization", `Bearer ${token}`)
      .set("idempotency-key", "emotion-http-create-0001")
      .send(createBody)
      .expect(201);
    const duplicate = await request(server)
      .post("/api/v1/emotion-check-ins")
      .set("authorization", `Bearer ${token}`)
      .set("idempotency-key", "emotion-http-create-0002")
      .send({ ...createBody, emotion: "LOW" });
    assertProblem(
      duplicate,
      problem(409, "The request conflicts with current state", "CONFLICT"),
    );
    assert.equal(repository.documents.length, 1);
  });
});

void test("MB-089 UTCID04 rejects an emotion intensity outside 1..5 with 400", async () => {
  await withApp(async (server, repository, token) => {
    for (const intensity of [0, 6]) {
      const response = await request(server)
        .post("/api/v1/emotion-check-ins")
        .set("authorization", `Bearer ${token}`)
        .set(
          "idempotency-key",
          `emotion-http-intensity-${String(intensity)}000`,
        )
        .send({ ...createBody, intensity });
      assertProblem(response, validation);
    }
    assert.equal(repository.documents.length, 0);
  });
});

void test("MB-090 UTCID02 returns an empty history without another owner's check-ins", async () => {
  await withApp(async (server, repository, token) => {
    seed(repository, "2026-09-15", otherOwnerId);
    const response = await request(server)
      .get("/api/v1/emotion-check-ins")
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const body = response.body as {
      items: unknown[];
      page: { hasMore: boolean };
    };
    assert.deepEqual(body.items, []);
    assert.equal(body.page.hasMore, false);
  });
});

void test("MB-090 UTCID03 returns the next newest-first history page from a valid before cursor", async () => {
  await withApp(async (server, repository, token) => {
    for (const localDate of ["2026-09-14", "2026-09-15", "2026-09-16"])
      seed(repository, localDate);
    const first = await request(server)
      .get("/api/v1/emotion-check-ins?limit=2")
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const firstBody = first.body as {
      items: { localDate: string }[];
      page: { hasMore: boolean; nextBefore?: string };
    };
    assert.deepEqual(
      firstBody.items.map((item) => item.localDate),
      ["2026-09-16", "2026-09-15"],
    );
    assert.equal(firstBody.page.hasMore, true);
    assert.equal(firstBody.page.nextBefore, "2026-09-15");
    const next = await request(server)
      .get(
        `/api/v1/emotion-check-ins?limit=2&before=${firstBody.page.nextBefore}`,
      )
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const nextBody = next.body as {
      items: { localDate: string }[];
      page: { hasMore: boolean };
    };
    assert.deepEqual(
      nextBody.items.map((item) => item.localDate),
      ["2026-09-14"],
    );
    assert.equal(nextBody.page.hasMore, false);
  });
});

void test("MB-090 UTCID04 rejects an invalid history cursor with 400", async () => {
  await withApp(async (server, _repository, token) => {
    for (const before of ["not-a-date", "2026-13-40"]) {
      const response = await request(server)
        .get(`/api/v1/emotion-check-ins?before=${before}`)
        .set("authorization", `Bearer ${token}`);
      assertProblem(response, validation);
    }
  });
});

void test("MB-090 UTCID05 requires authentication to list emotion history", async () => {
  await withApp(async (server) => {
    assertProblem(
      await request(server).get("/api/v1/emotion-check-ins"),
      unauthenticated,
    );
  });
});

void test("MB-091 UTCID03 returns 404 for a future local date that has no check-in", async () => {
  await withApp(async (server, _repository, token) => {
    const response = await request(server)
      .get("/api/v1/emotion-check-ins/2026-09-20")
      .set("authorization", `Bearer ${token}`);
    assertProblem(response, notFound);
  });
});

void test("MB-091 UTCID05 requires authentication to read a check-in by date", async () => {
  await withApp(async (server, repository) => {
    seed(repository, today);
    assertProblem(
      await request(server).get(`/api/v1/emotion-check-ins/${today}`),
      unauthenticated,
    );
  });
});

void test("MB-092 UTCID03 returns 404 when updating a date without a check-in", async () => {
  await withApp(async (server, _repository, token) => {
    const response = await request(server)
      .patch(`/api/v1/emotion-check-ins/${today}`)
      .set("authorization", `Bearer ${token}`)
      .set("idempotency-key", "emotion-http-update-0001")
      .set("if-match-revision", "1")
      .send({ emotion: "LOW", intensity: 2 });
    assertProblem(response, notFound);
  });
});

void test("MB-092 UTCID04 rejects an updated intensity outside 1..5 with 400", async () => {
  await withApp(async (server, repository, token) => {
    seed(repository, today);
    for (const intensity of [0, 6]) {
      const response = await request(server)
        .patch(`/api/v1/emotion-check-ins/${today}`)
        .set("authorization", `Bearer ${token}`)
        .set("idempotency-key", `emotion-http-update-${String(intensity)}000`)
        .set("if-match-revision", "1")
        .send({ emotion: "LOW", intensity });
      assertProblem(response, validation);
    }
    assert.equal(repository.documents[0]?.currentRevision, 1);
  });
});

void test("MB-093 UTCID03 returns 404 when deleting a date without a check-in", async () => {
  await withApp(async (server, _repository, token) => {
    const response = await request(server)
      .delete("/api/v1/emotion-check-ins/2026-09-10")
      .set("authorization", `Bearer ${token}`)
      .set("idempotency-key", "emotion-http-delete-0001");
    assertProblem(response, notFound);
  });
});

void test("MB-094 UTCID03 returns consented emotion AI context with no items when no check-ins exist", async () => {
  await withApp(async (server, _repository, token) => {
    const response = await request(server)
      .get("/api/v1/emotion-check-in-context?purpose=AI_REFLECTION")
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const body = response.body as {
      consent: { type: string };
      items: unknown[];
    };
    assert.equal(body.consent.type, "AI_CONTEXT_PROCESSING");
    assert.deepEqual(body.items, []);
  });
});

void test("MB-094 UTCID04 tombstones a deleted check-in and builds AI context from the repository's non-deleted list", async () => {
  await withApp(async (server, repository, token) => {
    seed(repository, "2026-09-15");
    seed(repository, "2026-09-16");
    await request(server)
      .delete("/api/v1/emotion-check-ins/2026-09-15")
      .set("authorization", `Bearer ${token}`)
      .set("idempotency-key", "emotion-http-delete-0002")
      .expect(200);
    assert.equal(repository.documents[0]?.deleted, true);
    const response = await request(server)
      .get("/api/v1/emotion-check-in-context?purpose=AI_REFLECTION")
      .set("authorization", `Bearer ${token}`)
      .expect(200);
    const body = response.body as { items: { localDate: string }[] };
    assert.deepEqual(
      body.items.map((item) => item.localDate),
      ["2026-09-16"],
    );
  });
});
