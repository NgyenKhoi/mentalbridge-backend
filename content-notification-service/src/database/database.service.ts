import { Inject, Injectable, Logger, type OnModuleDestroy } from '@nestjs/common';
import { Pool, type PoolClient, type QueryResult, type QueryResultRow } from 'pg';

import { CONFIGURATION_TOKEN } from '../application.tokens.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';

type QueryParameter = string | number | boolean | Date | Buffer | readonly string[] | null;

export interface DatabaseClient {
  query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    parameters?: QueryParameter[],
  ): Promise<QueryResult<T>>;
}

export interface ReadinessProbe {
  check(): Promise<void>;
}

@Injectable()
export class DatabaseService implements ReadinessProbe, OnModuleDestroy {
  private readonly logger = new Logger(DatabaseService.name);
  private readonly pool: Pool;

  constructor(
    @Inject(CONFIGURATION_TOKEN)
    configuration: ServiceConfiguration,
  ) {
    this.pool = new Pool({
      connectionString: configuration.DATABASE_URL,
      max: configuration.DB_POOL_MAX,
      idleTimeoutMillis: configuration.DB_IDLE_TIMEOUT_MS,
      connectionTimeoutMillis: configuration.DB_CONNECT_TIMEOUT_MS,
    });
    // pg emits idle-client failures here; without a listener Node ends the process.
    this.pool.on('error', (error) => {
      this.logger.error(`Idle PostgreSQL connection failed (${error.name})`);
    });
  }

  query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    parameters?: QueryParameter[],
  ): Promise<QueryResult<T>> {
    return this.pool.query<T>(text, parameters);
  }

  async withTransaction<T>(operation: (client: DatabaseClient) => Promise<T>): Promise<T> {
    const client: PoolClient = await this.pool.connect();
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
  }

  async check(): Promise<void> {
    await this.pool.query('SELECT 1');
  }

  async onModuleDestroy(): Promise<void> {
    await this.pool.end();
  }
}
