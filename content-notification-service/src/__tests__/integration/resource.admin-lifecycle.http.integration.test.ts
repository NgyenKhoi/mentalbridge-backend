import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import type { Server } from 'node:http';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { INestApplication } from '@nestjs/common';
import { exportSPKI, generateKeyPair, SignJWT, type KeyLike } from 'jose';
import { Pool } from 'pg';
import request from 'supertest';
import { GenericContainer, Wait, type StartedTestContainer } from 'testcontainers';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

import { createApplication } from '../../application.js';
import type { ServiceConfiguration } from '../../configuration/configuration.js';
import { DatabaseService } from '../../database/database.service.js';
import { ResourceRepository } from '../../resources/resource.repository.js';

const ADMIN_ID = 'a1000000-0000-4000-8000-000000000001';
const REVIEWER_ID = 'a1000000-0000-4000-8000-000000000002';
const ISSUER = 'https://identity.local.mentalbridge';
const AUDIENCE = 'mentalbridge-api';
const context = { actorId: ADMIN_ID, correlationId: 'c1000000-0000-4000-8000-000000000001' };
const migrationDirectory = fileURLToPath(new URL('../../../migrations', import.meta.url));

const baseCreate = {
  category: 'ARTICLE' as const,
  locale: 'vi-VN',
  title: 'Lifecycle fixture',
  summary: 'Admin lifecycle fixture',
  contentBody: 'Body',
  externalUrl: null,
  sourceOrganization: 'MentalBridge test fixture',
  sourceTitle: 'Reviewed integration fixture',
  sourceUrl: 'https://example.com/reviewed-resource',
  sourceReviewNote: 'Fixture provenance for admin lifecycle coverage.',
  sourceRetrievedAt: new Date('2026-10-01T00:00:00Z'),
  sourceContentHash: 'b'.repeat(64),
};

describe('admin resource lifecycle over HTTP on owned PostgreSQL', () => {
  let container: StartedTestContainer;
  let pool: Pool;
  let database: DatabaseService;
  let repository: ResourceRepository;
  let app: INestApplication;
  let privateKey: KeyLike;

  beforeAll(async () => {
    container = await new GenericContainer('postgres:16-alpine')
      .withEnvironment({
        POSTGRES_USER: 'test_user',
        POSTGRES_PASSWORD: 'test_password',
        POSTGRES_DB: 'test_db',
      })
      .withExposedPorts(5432)
      .withWaitStrategy(Wait.forLogMessage('database system is ready to accept connections', 2))
      .start();
    const connectionString = `postgres://test_user:test_password@${container.getHost()}:${String(container.getMappedPort(5432))}/test_db`;
    pool = new Pool({ connectionString });
    // Only the resource-schema migrations, as in resource.admin.integration.test.ts.
    for (const name of [
      '1_initial_schema.sql',
      '2_remove_hotline_catalogue.sql',
      '3_add_review_provenance_fields.sql',
      '4_add_idempotency_key.sql',
      '5_add_resource_command_records.sql',
      '6_add_resource_eligibility_v1.sql',
      '9_add_resource_source_provenance.sql',
      '14_add_resource_experience_model.sql',
      '19_complete_resource_editorial_lifecycle.sql',
      '23_add_content_admin_audit_outbox.sql',
    ]) {
      await pool.query(await readFile(join(migrationDirectory, name), 'utf8'));
    }

    const keys = await generateKeyPair('RS256');
    privateKey = keys.privateKey;
    const configuration: ServiceConfiguration = {
      NODE_ENV: 'test',
      PORT: 3003,
      DATABASE_URL: connectionString,
      DB_POOL_MAX: 5,
      DB_IDLE_TIMEOUT_MS: 1_000,
      DB_CONNECT_TIMEOUT_MS: 10_000,
      LOG_LEVEL: 'silent',
      CORS_ORIGINS: '',
      SERVICE_NAME: 'content-notification-service',
      ALLOWED_ORIGINS: [],
      IDENTITY_JWT_ISSUER: ISSUER,
      IDENTITY_JWT_AUDIENCE: AUDIENCE,
      IDENTITY_JWT_PUBLIC_KEY: await exportSPKI(keys.publicKey),
      IDENTITY_JWT_CLOCK_TOLERANCE_SECONDS: 0,
      RESOURCE_REVIEWER_ACCOUNT_IDS: REVIEWER_ID,
      // Read only by the reminder activity client; no test here reaches it.
      JOURNAL_AI_SERVICE_URL: 'http://localhost:3005',
      JOURNAL_AI_SERVICE_TIMEOUT_MS: 2_000,
      JOURNAL_AI_REMINDER_SERVICE_TOKEN: undefined,
      REMINDER_SCHEDULER_ENABLED: false,
      REMINDER_SCHEDULER_INTERVAL_MS: 60_000,
      REMINDER_SCHEDULER_BATCH_SIZE: 100,
    };
    database = new DatabaseService(configuration);
    repository = new ResourceRepository(database);
    app = await createApplication(configuration, {
      readinessProbe: { check: async () => undefined },
      resourceRepository: repository,
    });
    await app.init();
  }, 120_000);

  afterAll(async () => {
    await app?.close();
    await database?.onModuleDestroy();
    await pool?.end();
    await container?.stop();
  });

  async function adminToken() {
    const now = Math.floor(Date.now() / 1000);
    return new SignJWT({ roles: ['ADMIN'] })
      .setProtectedHeader({ alg: 'RS256' })
      .setSubject(ADMIN_ID)
      .setIssuer(ISSUER)
      .setAudience(AUDIENCE)
      .setIssuedAt(now)
      .setNotBefore(now)
      .setExpirationTime(now + 300)
      .setJti(randomUUID())
      .sign(privateKey);
  }

  function server(): Server {
    return app.getHttpServer() as Server;
  }

  async function publishedResource(idempotencyKey: string) {
    const draft = await repository.create(baseCreate, idempotencyKey, context);
    await repository.review(
      draft.id,
      draft.version,
      'APPROVED',
      'SOURCE_AND_CONTENT_APPROVED',
      'content-resource-review-authority-v1',
      { actorId: REVIEWER_ID, correlationId: context.correlationId },
    );
    await expect(repository.publish(draft.id, draft.version, context)).resolves.toMatchObject({
      outcome: 'PUBLISHED',
    });
    return draft;
  }

  it('returns an empty admin catalogue without error', async () => {
    await pool.query('TRUNCATE resource CASCADE');
    const response = await request(server())
      .get('/api/v1/resources/admin/list')
      .set('authorization', `Bearer ${await adminToken()}`)
      .expect(200);

    expect(response.body).toEqual({ data: [], count: 0 });
  });

  it('returns not found for an unknown admin resource ID', async () => {
    const response = await request(server())
      .get(`/api/v1/resources/admin/${randomUUID()}`)
      .set('authorization', `Bearer ${await adminToken()}`)
      .expect(404);

    expect(response.headers['content-type']).toMatch(/^application\/problem\+json/);
    expect(response.body.code).toBe('RESOURCE_NOT_FOUND');
  });

  it('rejects a direct edit of a published resource and keeps its content', async () => {
    const published = await publishedResource('published-direct-edit');

    const response = await request(server())
      .patch(`/api/v1/resources/${published.id}?version=${String(published.version)}`)
      .set('authorization', `Bearer ${await adminToken()}`)
      .send({ title: 'Edited in place' })
      .expect(409);

    expect(response.body.code).toBe('INVALID_STATE_TRANSITION');
    await expect(repository.findById(published.id)).resolves.toMatchObject({
      status: 'PUBLISHED',
      title: baseCreate.title,
      version: published.version,
    });
  });

  it('returns a controlled conflict for deleting an unknown resource', async () => {
    const response = await request(server())
      .delete(`/api/v1/resources/${randomUUID()}?version=0`)
      .set('authorization', `Bearer ${await adminToken()}`)
      .expect(409);

    expect(response.headers['content-type']).toMatch(/^application\/problem\+json/);
    expect(response.body.code).toBe('INVALID_STATE_TRANSITION');
  });

  it('keeps a stable archived state when archive is repeated', async () => {
    const published = await publishedResource('repeat-archive');
    const token = await adminToken();
    const path = `/api/v1/resources/${published.id}/archive?version=${String(published.version)}`;

    const first = await request(server()).post(path).set('authorization', `Bearer ${token}`);
    expect(first.status).toBe(200);
    expect(first.body.status).toBe('ARCHIVED');

    const repeat = await request(server()).post(path).set('authorization', `Bearer ${token}`);
    expect(repeat.status).toBe(409);
    expect(repeat.body.code).toBe('INVALID_STATE_TRANSITION');

    await expect(repository.findById(published.id)).resolves.toMatchObject({
      status: 'ARCHIVED',
      version: published.version,
    });
    const history = await pool.query<{ withdrawals: string; archives: string }>(
      `SELECT
         (SELECT count(*) FROM resource_publication_withdrawal WHERE resource_id = $1) AS withdrawals,
         (SELECT count(*) FROM resource_audit_event
          WHERE resource_id = $1 AND action = 'RESOURCE_ARCHIVED') AS archives`,
      [published.id],
    );
    expect(history.rows[0]).toEqual({ withdrawals: '1', archives: '1' });
  });
});
