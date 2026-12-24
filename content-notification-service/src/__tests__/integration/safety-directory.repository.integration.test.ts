import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { Pool } from 'pg';
import { GenericContainer, Wait, type StartedTestContainer } from 'testcontainers';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import type { DatabaseClient, DatabaseService } from '../../database/database.service.js';
import { SafetyDirectoryEntryWriteSchema } from '../../safety-directory/safety-directory.dto.js';
import { SafetyDirectoryRepository } from '../../safety-directory/safety-directory.repository.js';

const migration = (name: string) =>
  readFileSync(new URL(`../../../migrations/${name}`, import.meta.url), 'utf8');
const actorId = '10000000-0000-4000-8000-000000000001';
const context = { actorId, correlationId: '20000000-0000-4000-8000-000000000001' };

describe('safety directory PostgreSQL proximity', () => {
  let container: StartedTestContainer | undefined;
  let pool: Pool | undefined;
  let repository: SafetyDirectoryRepository;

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
    repository = new SafetyDirectoryRepository(db);
  });

  afterAll(async () => {
    await pool?.end();
    await container?.stop();
  });
  beforeEach(async () => {
    await pool!.query('TRUNCATE safety_directory_entry CASCADE');
  });

  async function entry(
    latitude: number | null,
    longitude: number | null,
    nationwide = false,
    id = randomUUID(),
  ) {
    await pool!.query(
      `INSERT INTO safety_directory_entry
      (id, name, entry_type, phone, address, latitude, longitude, active, source_name,
       source_reference, source_retrieved_at, reviewed_by, reviewed_at, verified_by, verified_at)
      VALUES ($1, 'Synthetic facility', 'FACILITY', 'not-dialable', 'Synthetic address', $2, $3,
        true, 'Synthetic source', 'test', now(), $4, now(), $4, now())`,
      [id, latitude, longitude, actorId],
    );
    await pool!.query(
      `INSERT INTO safety_directory_coverage
      (entry_id, ordinal, coverage_level, province_code, province_name)
      VALUES ($1, 0, $2, $3, $4)`,
      [
        id,
        nationwide ? 'NATIONWIDE' : 'PROVINCE',
        nationwide ? null : '79',
        nationwide ? null : 'Synthetic province',
      ],
    );
    return id;
  }

  it('orders by rounded-origin haversine distance then UUID, limits facilities to 20 and appends nationwide once', async () => {
    const tie1 = await entry(10.78, 106.67, false, '10000000-0000-4000-8000-000000000010');
    const tie2 = await entry(10.78, 106.67, false, '10000000-0000-4000-8000-000000000020');
    for (let index = 1; index <= 23; index++) await entry(10.78 + index / 100, 106.67);
    const nationwide = await entry(10.78, 106.67, true);
    await pool!.query(
      `INSERT INTO safety_directory_coverage
      (entry_id, ordinal, coverage_level, province_code, province_name)
      VALUES ($1, 1, 'PROVINCE', '79', 'Synthetic province')`,
      [nationwide],
    );
    const result = await repository.lookup({
      nearLocation: { latitude: 10.77777, longitude: 106.66666 },
    });
    expect(result.area).toBeNull();
    expect(result.entries).toHaveLength(21);
    expect(result.entries.slice(0, 2).map((row) => row.id)).toEqual([tie1, tie2]);
    expect(result.entries[0].distance_km).toBeCloseTo(0, 6);
    const distances = result.entries.slice(0, 20).map((row) => row.distance_km!);
    expect(distances).toEqual([...distances].sort((a, b) => a - b));
    expect(distances[2]).toBeCloseTo(1.11195, 4);
    expect(result.entries[20]).toMatchObject({ id: nationwide, distance_km: null });
  });

  it('excludes stale, inactive, future and unreviewed entries and facilities without coordinates', async () => {
    const current = await entry(0, 0);
    const stale = await entry(0, 0);
    await pool!.query(
      "UPDATE safety_directory_entry SET verified_at = now() - interval '90 days' WHERE id = $1",
      [stale],
    );
    const inactive = await entry(0, 0);
    await pool!.query('UPDATE safety_directory_entry SET active = false WHERE id = $1', [inactive]);
    const future = await entry(0, 0);
    await pool!.query(
      "UPDATE safety_directory_entry SET verified_at = now() + interval '1 day' WHERE id = $1",
      [future],
    );
    const unreviewed = await entry(0, 0);
    await pool!.query(
      'UPDATE safety_directory_entry SET active = false, reviewed_by = null, reviewed_at = null WHERE id = $1',
      [unreviewed],
    );
    const withoutCoordinates = await entry(null, null);
    expect(
      (await repository.lookup({ nearLocation: { latitude: 0, longitude: 0 } })).entries.map(
        (row) => row.id,
      ),
    ).toEqual([current]);
    expect(
      (await repository.lookup({ provinceCode: '79' })).entries.map((row) => row.id),
    ).toContain(withoutCoordinates);
  });

  it('returns no near results when only nationwide entries and facilities without coordinates exist', async () => {
    await entry(null, null);
    await entry(null, null, true);
    expect(
      (await repository.lookup({ nearLocation: { latitude: 0, longitude: 0 } })).entries,
    ).toEqual([]);
    expect((await repository.lookup({ provinceCode: '79' })).entries).toHaveLength(2);
  });

  it.each([
    [null, 0],
    [0, null],
    [90.01, 0],
    [-90.01, 0],
    [0, 180.01],
    [0, -180.01],
  ])('rejects invalid persisted coordinate pair %#', async (latitude, longitude) => {
    await expect(entry(latitude, longitude)).rejects.toThrow(
      /ck_safety_directory_(location_pair|latitude|longitude)/,
    );
  });

  it('creates, edits, preserves omitted location and clears explicit null with review invalidation', async () => {
    const write = SafetyDirectoryEntryWriteSchema.parse({
      name: 'Synthetic facility',
      type: 'FACILITY',
      phone: 'not-dialable',
      address: 'Synthetic address',
      coverage: [
        {
          level: 'PROVINCE',
          provinceCode: '79',
          provinceName: 'Synthetic province',
          districtCode: null,
          districtName: null,
        },
      ],
      sourceName: 'Synthetic source',
      sourceReference: 'test',
      sourceRetrievedAt: '2026-09-01T00:00:00Z',
      location: { latitude: 10.78, longitude: 106.67 },
    });
    const created = await repository.create(write, 'create-location', context);
    expect(created).toMatchObject({
      latitude: 10.78,
      longitude: 106.67,
      active: false,
      reviewed_at: null,
    });
    const reviewed = (await repository.review(created.id, created.record_version, context))!;
    const edited = (await repository.update(created.id, reviewed.record_version, {
      ...write,
      location: { latitude: 11, longitude: 107 },
    }))!;
    expect(edited).toMatchObject({
      latitude: 11,
      longitude: 107,
      active: false,
      reviewed_at: null,
      verified_at: null,
    });
    expect(await repository.update(created.id, reviewed.record_version, write)).toBeNull();
    const { location: omittedLocation, ...withoutLocation } = write;
    expect(omittedLocation).toBeDefined();
    const preserved = (await repository.update(
      created.id,
      edited.record_version,
      withoutLocation,
    ))!;
    expect(preserved).toMatchObject({ latitude: 11, longitude: 107 });
    const cleared = (await repository.update(created.id, preserved.record_version, {
      ...write,
      location: null,
    }))!;
    expect(cleared).toMatchObject({ latitude: null, longitude: null });
  });

  it('seeds ten coordinate pairs idempotently, skips LOW confidence and invalidates an existing review', async () => {
    await pool!.query(migration('review1/12_seed_safety_directory_reviewed_inventory.sql'));
    const id = '00000000-0000-4000-8000-000000000711';
    await repository.review(id, 0, context);
    const seed = migration('review1/14_seed_safety_directory_coordinates.sql');
    await pool!.query(seed);
    const first = await pool!
      .query(`SELECT id, latitude, longitude, active, reviewed_at, verified_at, record_version, updated_at
      FROM safety_directory_entry ORDER BY id`);
    expect(first.rows).toHaveLength(11);
    expect(first.rows.filter((row) => row.latitude !== null)).toHaveLength(10);
    expect(
      first.rows.every(
        (row) => !row.active && row.reviewed_at === null && row.verified_at === null,
      ),
    ).toBe(true);
    expect(first.rows.find((row) => row.id === id)).toMatchObject({
      latitude: '21.00340',
      longitude: '105.83871',
      record_version: '2',
    });
    expect(first.rows.find((row) => row.id.endsWith('71a'))).toMatchObject({
      latitude: null,
      longitude: null,
      record_version: '0',
    });
    await pool!.query(seed);
    expect(
      (
        await pool!
          .query(`SELECT id, latitude, longitude, active, reviewed_at, verified_at, record_version, updated_at
      FROM safety_directory_entry ORDER BY id`)
      ).rows,
    ).toEqual(first.rows);
    const reviewed = await repository.review(id, 2, context);
    expect(reviewed?.active).toBe(true);
    await pool!.query(seed);
    expect((await repository.listAdmin()).find((row) => row.id === id)).toMatchObject({
      latitude: 21.0034,
      longitude: 105.83871,
      active: true,
      record_version: 3,
    });
  });

  it('fills HCM cơ sở 4 once and asks for a new review', async () => {
    await pool!.query(migration('review1/12_seed_safety_directory_reviewed_inventory.sql'));
    await pool!.query(migration('review1/14_seed_safety_directory_coordinates.sql'));
    const site4 = (await repository.listAdmin()).find((row) => row.id.endsWith('71a'))!;
    await repository.review(site4.id, site4.record_version, context);
    const seed = migration('review1/15_seed_safety_directory_site4_coordinates.sql');
    await pool!.query(seed);
    const filled = (await repository.listAdmin()).find((row) => row.id === site4.id);
    expect(filled).toMatchObject({ latitude: 11.06286, longitude: 106.70773, active: false });
    await pool!.query(seed);
    expect((await repository.listAdmin()).find((row) => row.id === site4.id)).toEqual(filled);
  });

  it('does not overwrite coordinates supplied by an administrator before seeding', async () => {
    await pool!.query(migration('review1/12_seed_safety_directory_reviewed_inventory.sql'));
    const id = '00000000-0000-4000-8000-000000000712';
    await pool!.query(
      'UPDATE safety_directory_entry SET latitude = 1, longitude = 2 WHERE id = $1',
      [id],
    );
    await pool!.query(migration('review1/14_seed_safety_directory_coordinates.sql'));
    expect((await repository.listAdmin()).find((row) => row.id === id)).toMatchObject({
      latitude: 1,
      longitude: 2,
      record_version: 0,
    });
  });
});
