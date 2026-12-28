import { randomUUID } from 'node:crypto';

import { describe, expect, it, vi } from 'vitest';

import type { RedisService } from '../../src/database/redis.service.js';
import { SocketCredentialService } from '../../src/security/socket-credential.service.js';
import { testConfiguration } from '../fixtures/test-configuration.js';

describe('Socket credential exchange', () => {
  it('answers 401 for a bearer that expired within the clock tolerance', async () => {
    const execute = vi.fn();
    const service = new SocketCredentialService(
      { execute } as unknown as RedisService,
      testConfiguration('unused-public-key'),
    );

    await expect(
      service.issue(
        {
          accountId: randomUUID(),
          role: 'USER',
          tokenId: randomUUID(),
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) - 30,
        },
        'synthetic-identity-bearer',
      ),
    ).rejects.toMatchObject({ status: 401, code: 'AUTHENTICATION_EXPIRED' });
    expect(execute).not.toHaveBeenCalled();
  });
});
