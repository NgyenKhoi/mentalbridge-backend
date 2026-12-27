import type { INestApplication } from '@nestjs/common';
import { exportSPKI, generateKeyPair, SignJWT, type KeyLike } from 'jose';
import type { Server } from 'node:http';
import request from 'supertest';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { createApplication } from '../application.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import type { ResourceRepository } from '../resources/resource.repository.js';
import type { ResourceRow } from '../resources/resource.types.js';

const ADMIN_ID = 'a13e4567-e89b-42d3-a456-426614174000';
const USER_ID = 'b13e4567-e89b-42d3-a456-426614174000';
const RESOURCE_ID = 'c13e4567-e89b-42d3-a456-426614174000';
const CORRELATION_ID = 'd13e4567-e89b-42d3-a456-426614174000';
const ISSUER = 'https://identity.local.mentalbridge';
const AUDIENCE = 'mentalbridge-api';

let privateKey: KeyLike;
let publicKey: string;
let app: INestApplication | undefined;

const resource: ResourceRow = {
  id: RESOURCE_ID,
  category: 'ARTICLE',
  locale: 'vi-VN',
  title: 'Draft resource',
  summary: 'Draft summary',
  content_body: 'Draft body',
  external_url: null,
  source_organization: null,
  source_title: null,
  source_url: null,
  source_review_note: null,
  catalogue_visibility: 'LISTED',
  status: 'DRAFT',
  reviewed_by: null,
  reviewed_at: null,
  effective_at: null,
  expires_at: null,
  created_at: new Date('2026-09-01T00:00:00Z'),
  updated_at: new Date('2026-09-01T00:00:00Z'),
  version: 0,
};

const repository = {
  listPublished: vi.fn(async () => []),
  listAdmin: vi.fn(async () => [resource]),
  findById: vi.fn(async () => resource),
  findReviewDecision: vi.fn(async () => null),
  hasPublicationHistory: vi.fn(async () => false),
  findPublishedEligibleById: vi.fn(async () => null),
  findPublishedSnapshotById: vi.fn(async () => null),
  create: vi.fn(async () => resource),
  update: vi.fn(async () => resource),
  delete: vi.fn(async () => 'DELETED' as const),
  archive: vi.fn(async () => null),
  review: vi.fn(async () => null),
  publish: vi.fn(async () => ({ outcome: 'REVIEW_APPROVAL_REQUIRED' as const })),
  createVersion: vi.fn(async () => null),
  auditPublishBlocked: vi.fn(async () => undefined),
} as unknown as ResourceRepository;

beforeAll(async () => {
  const keys = await generateKeyPair('RS256');
  privateKey = keys.privateKey;
  publicKey = await exportSPKI(keys.publicKey);
});

beforeEach(async () => {
  vi.clearAllMocks();
  const configuration: ServiceConfiguration = {
    NODE_ENV: 'test',
    PORT: 3003,
    DATABASE_URL: 'postgres://test:test@localhost:5432/test',
    DB_POOL_MAX: 2,
    DB_IDLE_TIMEOUT_MS: 100,
    DB_CONNECT_TIMEOUT_MS: 100,
    LOG_LEVEL: 'silent',
    CORS_ORIGINS: '',
    SERVICE_NAME: 'content-notification-service',
    ALLOWED_ORIGINS: [],
    IDENTITY_JWT_ISSUER: ISSUER,
    IDENTITY_JWT_AUDIENCE: AUDIENCE,
    IDENTITY_JWT_PUBLIC_KEY: publicKey,
    IDENTITY_JWT_CLOCK_TOLERANCE_SECONDS: 0,
    RESOURCE_REVIEWER_ACCOUNT_IDS: ADMIN_ID,
    JOURNAL_AI_SERVICE_URL: 'http://localhost:3005',
    JOURNAL_AI_SERVICE_TIMEOUT_MS: 2_000,
    JOURNAL_AI_REMINDER_SERVICE_TOKEN: undefined,
    REMINDER_SCHEDULER_ENABLED: false,
    REMINDER_SCHEDULER_INTERVAL_MS: 60_000,
    REMINDER_SCHEDULER_BATCH_SIZE: 100,
  };
  app = await createApplication(configuration, {
    readinessProbe: { check: async () => undefined },
    resourceRepository: repository,
  });
  await app.init();
});

afterEach(async () => {
  await app?.close();
  app = undefined;
});

async function token(subject: string, roles: string[]) {
  const now = Math.floor(Date.now() / 1000);
  return new SignJWT({ roles })
    .setProtectedHeader({ alg: 'RS256' })
    .setSubject(subject)
    .setIssuer(ISSUER)
    .setAudience(AUDIENCE)
    .setIssuedAt(now)
    .setNotBefore(now)
    .setExpirationTime(now + 300)
    .setJti(crypto.randomUUID())
    .sign(privateKey);
}

function server(): Server {
  return app!.getHttpServer() as Server;
}

describe('resource HTTP and authorization boundary', () => {
  it('allows ADMIN to list every status and rejects USER', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const userToken = await token(USER_ID, ['USER']);

    const adminResponse = await request(server())
      .get('/api/v1/resources/admin/list?status=DRAFT')
      .set('authorization', `Bearer ${adminToken}`);
    expect(adminResponse.body).toMatchObject({
      data: [expect.objectContaining({ status: 'DRAFT' })],
    });
    expect(adminResponse.status).toBe(200);

    const forbidden = await request(server())
      .get('/api/v1/resources/admin/list')
      .set('authorization', `Bearer ${userToken}`)
      .expect(403);
    expect(forbidden.headers['content-type']).toMatch(/^application\/problem\+json/);
    expect(forbidden.body.code).toBe('FORBIDDEN');
  });

  it('returns stable Problem Details when the admin catalogue is unavailable', async () => {
    vi.mocked(repository.listAdmin).mockRejectedValueOnce(new Error('database unavailable'));
    const adminToken = await token(ADMIN_ID, ['ADMIN']);

    const response = await request(server())
      .get('/api/v1/resources/admin/list')
      .set('authorization', `Bearer ${adminToken}`)
      .set('x-correlation-id', CORRELATION_ID)
      .expect(503);

    expect(response.headers['content-type']).toMatch(/^application\/problem\+json/);
    expect(response.body).toMatchObject({
      code: 'DEPENDENCY_UNAVAILABLE',
      correlationId: CORRELATION_ID,
    });
  });

  it('returns draft detail only through the protected admin route', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const detail = await request(server())
      .get(`/api/v1/resources/admin/${RESOURCE_ID}`)
      .set('authorization', `Bearer ${adminToken}`)
      .expect(200);

    expect(detail.body).toMatchObject({
      id: RESOURCE_ID,
      status: 'DRAFT',
      version: 0,
      reviewDecision: null,
      isCorrectionDraft: false,
    });
    await request(server()).get(`/api/v1/resources/${RESOURCE_ID}?locale=vi-VN`).expect(404);
    expect(repository.findPublishedEligibleById).toHaveBeenCalledWith(
      RESOURCE_ID,
      'vi-VN',
      undefined,
    );
  });

  it('projects the immutable exact-version review decision only in admin detail', async () => {
    vi.mocked(repository.findReviewDecision).mockResolvedValueOnce({
      resourceId: RESOURCE_ID,
      contentVersion: '0',
      decision: 'REJECTED',
      reasonCode: 'SOURCE_REQUIRES_REVISION',
      authorityVersion: 'content-resource-review-authority-v1',
      reviewedBy: ADMIN_ID,
      reviewedAt: '2026-10-09T00:00:00.000Z',
    });
    vi.mocked(repository.hasPublicationHistory).mockResolvedValueOnce(true);
    const adminToken = await token(ADMIN_ID, ['ADMIN']);

    const response = await request(server())
      .get(`/api/v1/resources/admin/${RESOURCE_ID}`)
      .set('authorization', `Bearer ${adminToken}`)
      .expect(200);

    expect(response.body).toMatchObject({
      reviewDecision: {
        decision: 'REJECTED',
        reasonCode: 'SOURCE_REQUIRES_REVISION',
        contentVersion: '0',
      },
      isCorrectionDraft: true,
    });
  });

  it('exposes and verifies the exact public content version without admin provenance', async () => {
    vi.mocked(repository.findPublishedEligibleById).mockResolvedValueOnce({
      ...resource,
      status: 'PUBLISHED',
      source_organization: 'NHS',
      source_title: 'Reviewed source',
      source_url: 'https://www.nhs.uk/mental-health/',
      source_review_note: 'Reviewed for catalogue use',
      reviewed_by: ADMIN_ID,
      reviewed_at: new Date('2026-09-01T01:00:00Z'),
    });

    const response = await request(server())
      .get(`/api/v1/resources/${RESOURCE_ID}?locale=vi-VN&contentVersion=0`)
      .expect(200);
    expect(response.body.contentBody).toBe('Draft body');
    expect(response.body).toMatchObject({
      sourceOrganization: 'NHS',
      sourceTitle: 'Reviewed source',
      sourceUrl: 'https://www.nhs.uk/mental-health/',
      sourceReviewNote: 'Reviewed for catalogue use',
      contentVersion: '0',
    });
    expect(repository.findPublishedEligibleById).toHaveBeenCalledWith(RESOURCE_ID, 'vi-VN', '0');
    expect(response.body).not.toHaveProperty('reviewedBy');
    expect(response.body).not.toHaveProperty('version');
  });

  it('resolves an archived exact version from its immutable publication snapshot', async () => {
    vi.mocked(repository.findPublishedSnapshotById).mockResolvedValueOnce({
      ...resource,
      status: 'PUBLISHED',
      reviewed_by: ADMIN_ID,
      reviewed_at: new Date('2026-09-01T01:00:00Z'),
      source_review_status: 'REVIEWED',
    });

    const response = await request(server())
      .get(`/api/v1/resources/${RESOURCE_ID}?locale=vi-VN&contentVersion=0`)
      .expect(200);

    expect(response.body).toMatchObject({ id: RESOURCE_ID, contentVersion: '0' });
    expect(repository.findPublishedSnapshotById).toHaveBeenCalledWith(RESOURCE_ID, 'vi-VN', '0');
    expect(response.body).not.toHaveProperty('reviewDecision');
    expect(response.body).not.toHaveProperty('reviewedBy');
  });

  it('rejects malformed public content versions', async () => {
    await request(server())
      .get(`/api/v1/resources/${RESOURCE_ID}?locale=vi-VN&contentVersion=latest`)
      .expect(400);
    expect(repository.findPublishedEligibleById).not.toHaveBeenCalled();
  });

  it('preserves validation Problem Details and field violations', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const response = await request(server())
      .post('/api/v1/resources')
      .set('authorization', `Bearer ${adminToken}`)
      .set('idempotency-key', 'create-1')
      .set('x-correlation-id', CORRELATION_ID)
      .send({ category: 'ARTICLE', title: '', summary: '' })
      .expect(422);

    expect(response.headers['content-type']).toMatch(/^application\/problem\+json/);
    expect(response.headers['x-correlation-id']).toBe(CORRELATION_ID);
    expect(response.body).toMatchObject({
      code: 'VALIDATION_ERROR',
      correlationId: CORRELATION_ID,
    });
    expect(response.body.fieldViolations).toEqual(
      expect.arrayContaining([expect.objectContaining({ field: 'title' })]),
    );
  });

  it('rejects client attempts to set the server-owned review state', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    for (const requestBuilder of [
      () =>
        request(server())
          .post('/api/v1/resources')
          .set('authorization', `Bearer ${adminToken}`)
          .set('idempotency-key', 'forged-review-create')
          .send({
            category: 'ARTICLE',
            title: 'Title',
            summary: 'Summary',
            contentBody: 'Body',
            sourceReviewStatus: 'REVIEWED',
          }),
      () =>
        request(server())
          .patch(`/api/v1/resources/${RESOURCE_ID}?version=0`)
          .set('authorization', `Bearer ${adminToken}`)
          .send({ sourceReviewStatus: 'REVIEWED' }),
    ]) {
      const response = await requestBuilder().expect(422);
      expect(response.body).toMatchObject({ code: 'VALIDATION_ERROR' });
    }
    expect(repository.create).not.toHaveBeenCalled();
    expect(repository.update).not.toHaveBeenCalled();
  });

  it('requires an idempotency key and forwards actor-scoped command context', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    await request(server())
      .post('/api/v1/resources')
      .set('authorization', `Bearer ${adminToken}`)
      .send({ category: 'ARTICLE', title: 'Title', summary: 'Summary', contentBody: 'Body' })
      .expect(400);

    await request(server())
      .post('/api/v1/resources')
      .set('authorization', `Bearer ${adminToken}`)
      .set('idempotency-key', 'create-2')
      .set('x-correlation-id', CORRELATION_ID)
      .send({ category: 'ARTICLE', title: 'Title', summary: 'Summary', contentBody: 'Body' })
      .expect(201);

    expect(repository.create).toHaveBeenCalledWith(
      expect.objectContaining({ title: 'Title' }),
      'create-2',
      { actorId: ADMIN_ID, correlationId: CORRELATION_ID },
    );
  });

  it('rejects VIDEO drafts without a verified YouTube URL', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);

    const missingUrl = await request(server())
      .post('/api/v1/resources')
      .set('authorization', `Bearer ${adminToken}`)
      .set('idempotency-key', 'create-video-missing-url')
      .send({ category: 'VIDEO', title: 'Video', summary: 'Summary', contentBody: 'Body' })
      .expect(422);
    expect(missingUrl.body.fieldViolations).toEqual(
      expect.arrayContaining([expect.objectContaining({ field: 'externalUrl' })]),
    );

    const untrustedUrl = await request(server())
      .post('/api/v1/resources')
      .set('authorization', `Bearer ${adminToken}`)
      .set('idempotency-key', 'create-video-untrusted-url')
      .send({
        category: 'VIDEO',
        title: 'Video',
        summary: 'Summary',
        contentBody: 'Body',
        externalUrl: 'https://example.com/video',
      })
      .expect(422);
    expect(untrustedUrl.body.fieldViolations).toEqual(
      expect.arrayContaining([expect.objectContaining({ field: 'externalUrl' })]),
    );
  });

  it('rejects VIDEO updates that remove or replace the verified YouTube URL', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const video = {
      ...resource,
      category: 'VIDEO' as const,
      external_url: 'https://www.youtube.com/watch?v=wfDTp2GogaQ',
    };
    vi.mocked(repository.findById).mockResolvedValueOnce(video).mockResolvedValueOnce(video);

    for (const externalUrl of [null, 'https://example.com/video']) {
      const response = await request(server())
        .patch(`/api/v1/resources/${RESOURCE_ID}?version=0`)
        .set('authorization', `Bearer ${adminToken}`)
        .send({ externalUrl })
        .expect(422);
      expect(response.body).toMatchObject({
        code: 'VALIDATION_ERROR',
        fieldViolations: [
          expect.objectContaining({
            field: 'externalUrl',
            message: 'VIDEO resources require a verified HTTPS YouTube URL',
          }),
        ],
      });
    }
    expect(repository.update).not.toHaveBeenCalled();
  });

  it('updates only the fields present in a partial draft edit', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);

    await request(server())
      .patch(`/api/v1/resources/${RESOURCE_ID}?version=0`)
      .set('authorization', `Bearer ${adminToken}`)
      .set('x-correlation-id', CORRELATION_ID)
      .send({ title: 'New title' })
      .expect(200);

    expect(repository.update).toHaveBeenCalledWith(
      RESOURCE_ID,
      { title: 'New title', version: 0 },
      { actorId: ADMIN_ID, correlationId: CORRELATION_ID },
    );
  });

  it('requires optimistic versioning for delete', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    await request(server())
      .delete(`/api/v1/resources/${RESOURCE_ID}`)
      .set('authorization', `Bearer ${adminToken}`)
      .expect(400);

    vi.mocked(repository.delete).mockResolvedValueOnce('INVALID_STATE');
    const stale = await request(server())
      .delete(`/api/v1/resources/${RESOURCE_ID}?version=9`)
      .set('authorization', `Bearer ${adminToken}`)
      .expect(409);
    expect(stale.body.code).toBe('INVALID_STATE_TRANSITION');

    vi.mocked(repository.delete).mockResolvedValueOnce('CORRECTION_DRAFT_PRESERVED');
    const correction = await request(server())
      .delete(`/api/v1/resources/${RESOURCE_ID}?version=1`)
      .set('authorization', `Bearer ${adminToken}`)
      .expect(409);
    expect(correction.body.code).toBe('CORRECTION_DRAFT_DISCARD_NOT_SUPPORTED');
  });

  it('keeps publish blocked without an exact approved review decision', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const response = await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/publish?version=0`)
      .set('authorization', `Bearer ${adminToken}`)
      .send({})
      .expect(409);

    expect(response.body.code).toBe('REVIEW_APPROVAL_REQUIRED');
    expect(repository.auditPublishBlocked).toHaveBeenCalledWith(RESOURCE_ID, 0, {
      actorId: ADMIN_ID,
      correlationId: expect.any(String),
    });
    expect(repository.update).not.toHaveBeenCalled();
    expect(repository.archive).not.toHaveBeenCalled();
  });

  it('distinguishes missing, stale, and invalid publication outcomes', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const cases = [
      ['RESOURCE_NOT_FOUND', 404, 'RESOURCE_NOT_FOUND'],
      ['RESOURCE_VERSION_CONFLICT', 409, 'RESOURCE_VERSION_CONFLICT'],
      ['INVALID_STATE_TRANSITION', 409, 'INVALID_STATE_TRANSITION'],
    ] as const;

    for (const [outcome, status, code] of cases) {
      vi.mocked(repository.publish).mockResolvedValueOnce({ outcome });
      const response = await request(server())
        .post(`/api/v1/resources/${RESOURCE_ID}/publish?version=9`)
        .set('authorization', `Bearer ${adminToken}`)
        .expect(status);
      expect(response.body.code).toBe(code);
    }
    expect(repository.auditPublishBlocked).toHaveBeenCalledTimes(2);
  });

  it('fails every editorial command closed for USER and SPECIALIST roles', async () => {
    for (const role of ['USER', 'SPECIALIST']) {
      const accessToken = await token(USER_ID, [role]);
      const calls = [
        () => request(server()).post('/api/v1/resources'),
        () => request(server()).patch(`/api/v1/resources/${RESOURCE_ID}?version=0`),
        () => request(server()).delete(`/api/v1/resources/${RESOURCE_ID}?version=0`),
        () => request(server()).post(`/api/v1/resources/${RESOURCE_ID}/review?version=0`),
        () => request(server()).post(`/api/v1/resources/${RESOURCE_ID}/publish?version=0`),
        () => request(server()).post(`/api/v1/resources/${RESOURCE_ID}/archive?version=0`),
        () => request(server()).post(`/api/v1/resources/${RESOURCE_ID}/versions?version=0`),
      ];
      for (const buildCall of calls) {
        await buildCall().set('authorization', `Bearer ${accessToken}`).send({}).expect(403);
      }
    }
  });

  it('records a configured-authority approval only with complete source provenance', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    const reviewedResource = {
      ...resource,
      source_organization: 'MentalBridge test',
      source_title: 'Reviewed source',
      source_url: 'https://example.com/source',
      source_review_note: 'Reviewed for controlled publication.',
      source_retrieved_at: new Date('2026-10-01T00:00:00Z'),
      source_content_hash: 'a'.repeat(64),
    };
    vi.mocked(repository.findById).mockResolvedValueOnce(reviewedResource);
    vi.mocked(repository.review).mockResolvedValueOnce({
      resourceId: RESOURCE_ID,
      contentVersion: '0',
      decision: 'APPROVED',
      reasonCode: 'SOURCE_AND_CONTENT_APPROVED',
      authorityVersion: 'content-resource-review-authority-v1',
      reviewedBy: ADMIN_ID,
      reviewedAt: '2026-10-09T00:00:00.000Z',
    });

    await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/review?version=0`)
      .set('authorization', `Bearer ${adminToken}`)
      .set('x-correlation-id', CORRELATION_ID)
      .send({ decision: 'APPROVED', reasonCode: 'SOURCE_AND_CONTENT_APPROVED' })
      .expect(200)
      .expect(({ body }) => {
        expect(body).toMatchObject({ decision: 'APPROVED', contentVersion: '0' });
      });
  });

  it('records an explicit configured-authority rejection without claiming approval', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    vi.mocked(repository.review).mockResolvedValueOnce({
      resourceId: RESOURCE_ID,
      contentVersion: '0',
      decision: 'REJECTED',
      reasonCode: 'SOURCE_REQUIRES_REVISION',
      authorityVersion: 'content-resource-review-authority-v1',
      reviewedBy: ADMIN_ID,
      reviewedAt: '2026-10-09T00:00:00.000Z',
    });

    const response = await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/review?version=0`)
      .set('authorization', `Bearer ${adminToken}`)
      .send({ decision: 'REJECTED', reasonCode: 'SOURCE_REQUIRES_REVISION' })
      .expect(200);

    expect(response.body).toMatchObject({ decision: 'REJECTED', contentVersion: '0' });
    expect(repository.review).toHaveBeenCalledWith(
      RESOURCE_ID,
      0,
      'REJECTED',
      'SOURCE_REQUIRES_REVISION',
      'content-resource-review-authority-v1',
      expect.objectContaining({ actorId: ADMIN_ID }),
    );
  });

  it('fails closed for an unconfigured reviewer and incomplete provenance', async () => {
    const unconfiguredAdminToken = await token(USER_ID, ['ADMIN']);
    await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/review?version=0`)
      .set('authorization', `Bearer ${unconfiguredAdminToken}`)
      .send({ decision: 'APPROVED', reasonCode: 'SOURCE_AND_CONTENT_APPROVED' })
      .expect(403)
      .expect(({ body }) => {
        expect(body.code).toBe('RESOURCE_REVIEW_AUTHORITY_REQUIRED');
      });

    const configuredAdminToken = await token(ADMIN_ID, ['ADMIN']);
    await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/review?version=0`)
      .set('authorization', `Bearer ${configuredAdminToken}`)
      .send({ decision: 'APPROVED', reasonCode: 'SOURCE_AND_CONTENT_APPROVED' })
      .expect(422)
      .expect(({ body }) => {
        expect(body.code).toBe('RESOURCE_PROVENANCE_INCOMPLETE');
      });

    expect(repository.review).not.toHaveBeenCalled();
  });

  it('publishes the immutable exact version after approval', async () => {
    const adminToken = await token(ADMIN_ID, ['ADMIN']);
    vi.mocked(repository.publish).mockResolvedValueOnce({
      outcome: 'PUBLISHED',
      resource: {
        ...resource,
        status: 'PUBLISHED',
        reviewed_by: ADMIN_ID,
        reviewed_at: new Date('2026-10-09T00:00:00Z'),
        source_review_status: 'REVIEWED',
      },
    });

    await request(server())
      .post(`/api/v1/resources/${RESOURCE_ID}/publish?version=0`)
      .set('authorization', `Bearer ${adminToken}`)
      .set('x-correlation-id', CORRELATION_ID)
      .expect(200)
      .expect(({ body }) => expect(body).toMatchObject({ status: 'PUBLISHED' }));

    expect(repository.auditPublishBlocked).not.toHaveBeenCalled();
  });
});
