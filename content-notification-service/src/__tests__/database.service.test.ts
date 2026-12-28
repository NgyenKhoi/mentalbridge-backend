import { Logger } from '@nestjs/common';
import type { Pool } from 'pg';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { ServiceConfiguration } from '../configuration/configuration.js';
import { DatabaseService } from '../database/database.service.js';

afterEach(() => vi.restoreAllMocks());

describe('DatabaseService', () => {
  it('survives an idle connection error and logs it without the driver message', async () => {
    const error = vi.spyOn(Logger.prototype, 'error').mockImplementation(() => undefined);
    const service = new DatabaseService({
      DATABASE_URL: 'postgres://test:test@localhost:5432/test',
    } as ServiceConfiguration);
    const pool = (service as unknown as { pool: Pool }).pool;

    expect(() =>
      pool.emit('error', new Error('terminating connection for user private'), undefined as never),
    ).not.toThrow();

    expect(error).toHaveBeenCalledWith('Idle PostgreSQL connection failed (Error)');
    await service.onModuleDestroy();
  });
});
