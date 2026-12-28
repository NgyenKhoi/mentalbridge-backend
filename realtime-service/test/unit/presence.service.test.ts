import { randomUUID } from 'node:crypto';

import { beforeEach, describe, expect, it, vi } from 'vitest';

import type { RedisService } from '../../src/database/redis.service.js';
import { PresenceService } from '../../src/presence/presence.service.js';
import { testConfiguration } from '../fixtures/test-configuration.js';

describe('Appointment socket presence heartbeat', () => {
  const accountId = randomUUID();
  const socketId = randomUUID();
  const get = vi.fn<(key: string) => Promise<string | null>>();
  const evaluate = vi.fn<() => Promise<number>>();
  const service = new PresenceService(
    {
      execute: (operation: (client: unknown) => unknown) =>
        Promise.resolve(operation({ get, eval: evaluate })),
    } as unknown as RedisService,
    testConfiguration('unused-public-key'),
  );

  beforeEach(() => {
    get.mockReset();
    evaluate.mockReset().mockResolvedValue(1);
  });

  it('registers the socket again when its presence key is lost', async () => {
    get.mockResolvedValue(null);

    await expect(service.heartbeat(accountId, socketId)).resolves.toBe('connected');
    expect(evaluate).toHaveBeenCalledExactlyOnceWith(
      expect.any(String),
      expect.objectContaining({
        keys: [`realtime:v1:account:${accountId}:connections`, `realtime:v1:socket:${socketId}`],
      }),
    );
  });

  it('keeps the connection bound when a lost socket registers again', async () => {
    get.mockResolvedValue(null);
    evaluate.mockResolvedValue(0);

    await expect(service.heartbeat(accountId, socketId)).resolves.toBe('limit_exceeded');
  });

  it('stays degraded when the key belongs to another account', async () => {
    get.mockResolvedValue(randomUUID());

    await expect(service.heartbeat(accountId, socketId)).resolves.toBe('degraded');
    expect(evaluate).not.toHaveBeenCalled();
  });
});
