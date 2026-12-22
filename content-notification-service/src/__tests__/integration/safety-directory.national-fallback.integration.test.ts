import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { Pool } from 'pg';
import { GenericContainer, Wait, type StartedTestContainer } from 'testcontainers';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

import type { DatabaseClient, DatabaseService } from '../../database/database.service.js';
import { SafetyDirectoryLookupSchema } from '../../safety-directory/safety-directory.dto.js';
import { SafetyDirectoryRepository } from '../../safety-directory/safety-directory.repository.js';
import { SafetyDirectoryService } from '../../safety-directory/safety-directory.service.js';

const migration = (name: string) =>
  readFileSync(new URL(`../../../migrations/${name}`, import.meta.url), 'utf8');
const actorId = '10000000-0000-4000-8000-000000000002';

describe('safety directory national fallback on owned PostgreSQL', () => {
  let container: StartedTestContainer | undefined;
  let pool: Pool | undefined;
  let service: SafetyDirectoryService;

  beforeAll(async () => {
    container = await new GenericContainer('postgres:16-alpine')
      .withEnvironment({
        POSTGRES_DB: 'directory_test',
        POSTGRES_USER: 'test',
        POSTGRES_PASSWORD: 'test',
      })
      .withExposedPorts(5432)
      .withWaitStrategy(Wait.forLogMessage('database system is ready to accept connections', 2))
      .start();
    const database = new Pool({
      host: container.getHost(),
      port: container.getMappedPort(5432),
      database: 'directory_test',
      user: 'test',
      password: 'test',
    });
    pool = database;
    // Only the safety-directory migrations, as in safety-directory.repository.integration.test.ts.
    for (const name of [
      '1_initial_schema.sql',
      '2_remove_hotline_catalogue.sql',
      '3_add_review_provenance_fields.sql',
      '4_add_idempotency_key.sql',
      '5_add_resource_command_records.sql',
      '6_add_resource_eligibility_v1.sql',
      '7_add_safety_directory.sql',
      '8_add_safety_directory_area_alias.sql',
      '23_add_content_admin_audit_outbox.sql',
      '35_add_safety_directory_coordinates.sql',
    ])
      await database.query(migration(name));
    const db = {
      query: database.query.bind(database),
      withTransaction: async <T>(operation: (client: DatabaseClient) => Promise<T>): Promise<T> => {
        const client = await database.connect();
        try {
          await client.query('BEGIN');
          const result = await operation(client);
          await client.query('COMMIT');
          return result;
        } catch (error) {
          await client.query('ROLLBACK');
          throw error;
        } finally {
          client.release();
        }
      },
    } as unknown as DatabaseService;
    service = new SafetyDirectoryService(new SafetyDirectoryRepository(db));
  }, 120_000);

  afterAll(async () => {
    await pool?.end();
    await container?.stop();
  });

  async function entry(
    coverage: { level: 'NATIONWIDE' } | { level: 'PROVINCE'; code: string },
    state: 'CURRENT' | 'STALE' | 'INACTIVE' = 'CURRENT',
  ) {
    const id = randomUUID();
    await pool!.query(
      `INSERT INTO safety_directory_entry
      (id, name, entry_type, phone, address, active, source_name,
       source_reference, source_retrieved_at, reviewed_by, reviewed_at, verified_by, verified_at)
      VALUES ($1, 'Synthetic support line', 'FACILITY', 'not-dialable', 'Synthetic address',
        $3, 'Synthetic source', 'test', now(), $2, now(), $2, now() - $4::interval)`,
      [id, actorId, state !== 'INACTIVE', state === 'STALE' ? '91 days' : '0 days'],
    );
    await pool!.query(
      `INSERT INTO safety_directory_coverage
      (entry_id, ordinal, coverage_level, province_code, province_name)
      VALUES ($1, 0, $2, $3, $4)`,
      coverage.level === 'NATIONWIDE'
        ? [id, 'NATIONWIDE', null, null]
        : [id, 'PROVINCE', coverage.code, 'Synthetic province'],
    );
    return id;
  }

  it('falls back to CURRENT nationwide records when no local area entry exists', async () => {
    await pool!.query('TRUNCATE safety_directory_entry CASCADE');
    const nationwide = await entry({ level: 'NATIONWIDE' });
    await entry({ level: 'NATIONWIDE' }, 'STALE');
    await entry({ level: 'NATIONWIDE' }, 'INACTIVE');
    await entry({ level: 'PROVINCE', code: '79' });

    expect(SafetyDirectoryLookupSchema.safeParse({}).success).toBe(false);
    const result = await service.lookup({ provinceCode: '01' });

    expect(result).toMatchObject({
      state: 'RESULTS',
      resolvedProvinceCode: '01',
      resolvedDistrictCode: null,
    });
    expect(result.entries.map(({ directoryEntryId }) => directoryEntryId)).toEqual([nationwide]);
  });
});
