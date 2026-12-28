import { randomBytes } from 'node:crypto';
import { ServiceUnavailableException } from '@nestjs/common';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { AppointmentPushReminderService } from '../appointment-reminders/appointment-push-reminder.service.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import {
  ExpoPushProvider,
  InvalidPushTokenError,
  TransientPushProviderError,
  UnknownPushProviderOutcomeError,
} from '../push-delivery/expo-push.provider.js';
import { PUSH_CHANNEL_ID, PUSH_SOUND } from '../push-delivery/push-copy.js';
import { PushDeviceRepository } from '../push-delivery/push-device.repository.js';
import { PushDeviceService } from '../push-delivery/push-device.service.js';
import { PushDeliveryWorker } from '../push-delivery/push-delivery.worker.js';
import { PushTokenCrypto } from '../push-delivery/push-token.crypto.js';

const encryptionKey = randomBytes(32).toString('base64');
const configuration = {
  CONTENT_PUSH_DELIVERY_ENABLED: true,
  CONTENT_PUSH_TOKEN_ENCRYPTION_KEY: encryptionKey,
  CONTENT_PUSH_PROVIDER_TIMEOUT_MS: 500,
  EXPO_PUSH_BASE_URL: 'https://exp.host',
  EXPO_ACCESS_TOKEN: 'synthetic-test-token',
} as ServiceConfiguration;

const sendGate = { authorizeClaim: vi.fn(async () => ({ decision: 'SEND' })) } as never;

afterEach(() => vi.unstubAllGlobals());

describe('native push delivery', () => {
  it('encrypts provider tokens with randomized authenticated encryption', () => {
    const crypto = new PushTokenCrypto(encryptionKey);
    const first = crypto.encrypt('ExponentPushToken[test-device-token]');
    const second = crypto.encrypt('ExponentPushToken[test-device-token]');

    expect(first.ciphertext).not.toBe('ExponentPushToken[test-device-token]');
    expect(first.ciphertext).not.toBe(second.ciphertext);
    expect(first.hash).toBe(second.hash);
    expect(crypto.decrypt(first.ciphertext, first.iv, first.authTag)).toBe(
      'ExponentPushToken[test-device-token]',
    );
  });

  it('checks every content group in each push query, including removal and achievement notices', async () => {
    const statements: string[] = [];
    const query = vi.fn(async (sql: string) => {
      statements.push(sql);
      return { rows: [], rowCount: 0 };
    });
    const repository = new PushDeviceRepository({
      query,
      withTransaction: (work: (client: unknown) => unknown) => work({ query }),
    } as never);

    await repository.materializeCandidates(10);
    await repository.settleIneligible();
    await repository.claim(10);
    await repository.isDeliverable('attempt');

    const groupChecks = statements.filter((sql) => sql.includes('p.group_'));
    expect(groupChecks).toHaveLength(4);
    for (const sql of groupChecks) {
      expect(sql).toMatch(
        /'COMMUNITY_POST_REMOVED'[^)]*\) THEN p\.group_community_interaction_enabled/,
      );
      expect(sql).toMatch(/'ACHIEVEMENT_EARNED'[^)]*\) THEN p\.group_streak_milestone_enabled/);
    }
  });

  it('registers against the authenticated owner and never returns the provider token', async () => {
    const register = vi.fn(async (_ownerId, input, encrypted) => ({
      installationId: input.installationId,
      platform: input.platform,
      provider: input.provider,
      permissionStatus: input.permissionStatus,
      status: 'ACTIVE' as const,
      appVersion: input.appVersion ?? null,
      lastRegisteredAt: '2026-10-22T00:00:00.000Z',
      version: 0,
      encrypted,
    }));
    const service = new PushDeviceService(
      { register, consumeCommandRateLimit: vi.fn(async () => true) } as never,
      configuration,
    );
    const result = await service.register(
      '10000000-0000-4000-8000-000000000001',
      '20000000-0000-4000-8000-000000000002',
      {
        platform: 'ANDROID',
        provider: 'EXPO',
        providerToken: 'ExponentPushToken[test-device-token]',
        permissionStatus: 'GRANTED',
        appVersion: '1.0.0',
      },
    );

    expect(register).toHaveBeenCalledWith(
      '10000000-0000-4000-8000-000000000001',
      expect.objectContaining({
        installationId: '20000000-0000-4000-8000-000000000002',
      }),
      expect.objectContaining({ hash: expect.stringMatching(/^[0-9a-f]{64}$/) }),
    );
    expect(result).not.toHaveProperty('providerToken');
  });

  it('refuses registration while delivery is off but still revokes', async () => {
    const register = vi.fn();
    const revoke = vi.fn(async () => true);
    const service = new PushDeviceService(
      { register, revoke, consumeCommandRateLimit: vi.fn(async () => true) } as never,
      { ...configuration, CONTENT_PUSH_DELIVERY_ENABLED: false },
    );
    const ownerId = '10000000-0000-4000-8000-000000000001';
    const installationId = '20000000-0000-4000-8000-000000000002';

    await expect(
      service.register(ownerId, installationId, {
        platform: 'ANDROID',
        provider: 'EXPO',
        providerToken: 'ExponentPushToken[test-device-token]',
        permissionStatus: 'GRANTED',
      }),
    ).rejects.toBeInstanceOf(ServiceUnavailableException);
    expect(register).not.toHaveBeenCalled();
    await expect(service.revoke(ownerId, installationId)).resolves.toBeUndefined();
    expect(revoke).toHaveBeenCalledWith(ownerId, installationId);
  });

  it('sends the reviewed copy, channel, sound and a closed data object to Expo', async () => {
    let payload: Record<string, unknown> = {};
    vi.stubGlobal(
      'fetch',
      vi.fn(async (_url, init?: RequestInit) => {
        payload = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return new Response(JSON.stringify({ data: { status: 'ok', id: 'ticket-1' } }), {
          status: 200,
        });
      }),
    );
    const provider = new ExpoPushProvider(configuration);
    const notificationId = '30000000-0000-4000-8000-000000000003';

    await expect(
      provider.send({
        token: 'ExponentPushToken[test-device-token]',
        notificationId,
        kind: 'JOURNAL_REMINDER',
        title: 'Bạn chưa viết nhật ký hôm nay',
        body: 'Nhật ký hôm nay vẫn đang mở.',
        action: { type: 'OPEN_JOURNAL', targetId: null, href: '/journal' },
      }),
    ).resolves.toBe('ticket-1');

    expect(payload).toEqual({
      to: 'ExponentPushToken[test-device-token]',
      title: 'Bạn chưa viết nhật ký hôm nay',
      body: 'Nhật ký hôm nay vẫn đang mở.',
      data: {
        notificationId,
        kind: 'JOURNAL_REMINDER',
        action: { type: 'OPEN_JOURNAL', targetId: null, href: '/journal' },
      },
      sound: PUSH_SOUND,
      channelId: PUSH_CHANNEL_ID,
      priority: 'high',
    });
  });

  it('sends generic copy for a kind outside the allowlist and a null action when absent', async () => {
    let payload: { title?: string; body?: string; data?: { action: unknown } } = {};
    vi.stubGlobal(
      'fetch',
      vi.fn(async (_url, init?: RequestInit) => {
        payload = JSON.parse(String(init?.body)) as typeof payload;
        return new Response(JSON.stringify({ data: { status: 'ok', id: 'ticket-2' } }), {
          status: 200,
        });
      }),
    );

    await new ExpoPushProvider(configuration).send({
      token: 'ExponentPushToken[test-device-token]',
      notificationId: '30000000-0000-4000-8000-000000000003',
      kind: 'COMMUNITY_COMMENT',
      title: 'Một người đã bình luận bài viết của bạn',
      body: 'Nội dung bình luận',
      action: null,
    });

    expect(payload.title).toBe('MentalBridge');
    expect(payload.body).toBe('Bạn có thông báo mới trên MentalBridge.');
    expect(payload.data?.action).toBeNull();
    expect(JSON.stringify(payload)).not.toContain('bình luận');
  });

  it('classifies invalid tokens and retryable provider failures', async () => {
    const provider = new ExpoPushProvider(configuration);
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              data: { status: 'error', details: { error: 'DeviceNotRegistered' } },
            }),
            { status: 200 },
          ),
      ),
    );
    await expect(
      provider.send({
        token: 'ExponentPushToken[invalid-device]',
        title: 'MentalBridge',
        notificationId: '30000000-0000-4000-8000-000000000003',
        actionType: null,
        actionTargetId: null,
      }),
    ).rejects.toBeInstanceOf(InvalidPushTokenError);

    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response('', { status: 429 })),
    );
    await expect(
      provider.send({
        token: 'ExponentPushToken[test-device-token]',
        title: 'MentalBridge',
        notificationId: '30000000-0000-4000-8000-000000000003',
        actionType: null,
        actionTargetId: null,
      }),
    ).rejects.toBeInstanceOf(TransientPushProviderError);

    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response('<html>accepted</html>', { status: 200 })),
    );
    await expect(
      provider.send({
        token: 'ExponentPushToken[test-device-token]',
        title: 'MentalBridge',
        notificationId: '30000000-0000-4000-8000-000000000003',
        actionType: null,
        actionTargetId: null,
      }),
    ).rejects.toBeInstanceOf(UnknownPushProviderOutcomeError);
  });

  it('maps Expo receipts without treating ticket acceptance as final delivery', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              data: {
                'ticket-ok': { status: 'ok' },
                'ticket-invalid': {
                  status: 'error',
                  details: { error: 'DeviceNotRegistered' },
                },
              },
            }),
            { status: 200 },
          ),
      ),
    );
    const receipts = await new ExpoPushProvider(configuration).getReceipts([
      'ticket-ok',
      'ticket-invalid',
      'ticket-pending',
    ]);

    expect(receipts.get('ticket-ok')).toEqual({ status: 'CONFIRMED' });
    expect(receipts.get('ticket-invalid')).toEqual({
      status: 'ERROR',
      code: 'DEVICE_NOT_REGISTERED',
    });
    expect(receipts.get('ticket-pending')).toEqual({ status: 'PENDING' });
  });

  it('prunes an invalid device without retrying or claiming delivery', async () => {
    const encrypted = new PushTokenCrypto(encryptionKey).encrypt(
      'ExponentPushToken[invalid-device]',
    );
    const repository = {
      materializeCandidates: vi.fn(async () => 1),
      settleIneligible: vi.fn(async () => undefined),
      claim: vi.fn(async () => [
        {
          id: 'attempt-1',
          deviceId: 'device-1',
          tokenCiphertext: encrypted.ciphertext,
          tokenIv: encrypted.iv,
          tokenAuthTag: encrypted.authTag,
          title: 'MentalBridge',
          body: 'Nội dung',
          kind: 'APPOINTMENT',
          ownerId: '10000000-0000-4000-8000-000000000001',
          timeZone: 'Asia/Ho_Chi_Minh',
          sourceIdentity: 'appointment:1',
          notificationId: '30000000-0000-4000-8000-000000000003',
          actionType: null,
          actionTargetId: null,
          attemptCount: 1,
          appointmentReminder: null,
        },
      ]),
      isDeliverable: vi.fn(async () => true),
      suppressClaim: vi.fn(),
      accepted: vi.fn(),
      failed: vi.fn(async () => undefined),
      unknown: vi.fn(),
      invalidateDevice: vi.fn(async () => undefined),
      claimReceipts: vi.fn(async () => []),
    };
    const provider = {
      send: vi.fn(async () => Promise.reject(new InvalidPushTokenError())),
      getReceipts: vi.fn(),
    };
    const worker = new PushDeliveryWorker(
      {
        ...configuration,
        CONTENT_PUSH_DELIVERY_ENABLED: true,
        CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
        CONTENT_PUSH_DELIVERY_INTERVAL_MS: 60_000,
        CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
        CONTENT_PUSH_RECEIPT_RETRY_DELAY_SECONDS: 300,
      } as ServiceConfiguration,
      repository as never,
      provider,
      { runDue: vi.fn(), authorizeClaim: vi.fn(async () => ({ outcome: 'SEND' })) } as never,
      sendGate,
    );

    await worker.runOnce();

    expect(repository.invalidateDevice).toHaveBeenCalledWith('device-1');
    expect(repository.failed).toHaveBeenCalledWith('attempt-1', 'DEVICE_NOT_REGISTERED', false);
    expect(repository.accepted).not.toHaveBeenCalled();
  });

  describe('daily reminder gate in the worker', () => {
    const reminderClaim = async () => {
      const encrypted = new PushTokenCrypto(encryptionKey).encrypt(
        'ExponentPushToken[reminder-device]',
      );
      return {
        id: 'attempt-reminder',
        deviceId: 'device-1',
        tokenCiphertext: encrypted.ciphertext,
        tokenIv: encrypted.iv,
        tokenAuthTag: encrypted.authTag,
        title: 'Bạn chưa viết nhật ký hôm nay',
        body: 'Nhật ký hôm nay vẫn đang mở.',
        kind: 'JOURNAL_REMINDER',
        ownerId: '10000000-0000-4000-8000-000000000001',
        timeZone: 'Asia/Ho_Chi_Minh',
        dailyReminderTime: '20:00',
        sourceIdentity: 'JOURNAL_REMINDER:2026-09-24',
        notificationId: '30000000-0000-4000-8000-000000000003',
        actionType: 'OPEN_JOURNAL',
        actionTargetId: null,
        attemptCount: 1,
        appointmentReminder: null,
      };
    };
    const run = async (
      decision: unknown,
      isDeliverable: () => Promise<boolean> = async () => true,
      onGate: () => void = () => undefined,
    ) => {
      const repository = {
        materializeCandidates: vi.fn(async () => 0),
        settleIneligible: vi.fn(),
        claim: vi.fn(async () => [await reminderClaim()]),
        isDeliverable: vi.fn(isDeliverable),
        suppressClaim: vi.fn(),
        deferClaim: vi.fn(),
        accepted: vi.fn(),
        claimReceipts: vi.fn(async () => []),
      };
      const provider = { send: vi.fn(async () => 'ticket-1'), getReceipts: vi.fn() };
      const worker = new PushDeliveryWorker(
        {
          ...configuration,
          CONTENT_PUSH_DELIVERY_ENABLED: true,
          CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
          CONTENT_PUSH_DELIVERY_INTERVAL_MS: 60_000,
          CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
          CONTENT_PUSH_RECEIPT_RETRY_DELAY_SECONDS: 300,
        } as ServiceConfiguration,
        repository as never,
        provider,
        { runDue: vi.fn(), authorizeClaim: vi.fn(async () => ({ outcome: 'SEND' })) } as never,
        {
          authorizeClaim: vi.fn(async () => {
            onGate();
            return decision;
          }),
        } as never,
      );
      await worker.runOnce();
      return { repository, provider };
    };

    it('suppresses the claim with the gate code and never calls the provider', async () => {
      const { repository, provider } = await run({
        decision: 'SUPPRESS',
        code: 'ACTIVITY_COMPLETED',
      });

      expect(repository.suppressClaim).toHaveBeenCalledWith(
        'attempt-reminder',
        'ACTIVITY_COMPLETED',
      );
      expect(provider.send).not.toHaveBeenCalled();
    });

    it('defers the claim to the gate time and never calls the provider', async () => {
      const availableAt = new Date('2026-09-24T13:00:00.000Z');
      const { repository, provider } = await run({
        decision: 'DEFER',
        availableAt,
        code: 'REMINDER_NOT_DUE',
      });

      expect(repository.deferClaim).toHaveBeenCalledWith(
        'attempt-reminder',
        availableAt,
        'REMINDER_NOT_DUE',
        expect.objectContaining({ dailyReminderTime: '20:00', timeZone: 'Asia/Ho_Chi_Minh' }),
      );
      expect(provider.send).not.toHaveBeenCalled();
    });

    it('hands the reviewed copy, kind and closed action to the provider on SEND', async () => {
      const { repository, provider } = await run({ decision: 'SEND' });

      expect(provider.send).toHaveBeenCalledWith({
        token: 'ExponentPushToken[reminder-device]',
        notificationId: '30000000-0000-4000-8000-000000000003',
        kind: 'JOURNAL_REMINDER',
        title: 'Bạn chưa viết nhật ký hôm nay',
        body: 'Nhật ký hôm nay vẫn đang mở.',
        action: { type: 'OPEN_JOURNAL', targetId: null, href: '/journal' },
      });
      expect(repository.accepted).toHaveBeenCalled();
    });

    it('suppresses without sending when push is turned off while the gate waits on Care', async () => {
      let deliverable = true;
      const { repository, provider } = await run(
        { decision: 'SEND' },
        async () => deliverable,
        () => {
          deliverable = false;
        },
      );

      expect(repository.isDeliverable).toHaveBeenCalledTimes(2);
      expect(repository.suppressClaim).toHaveBeenCalledWith(
        'attempt-reminder',
        'NOTIFICATION_UNAVAILABLE',
      );
      expect(provider.send).not.toHaveBeenCalled();
      expect(repository.accepted).not.toHaveBeenCalled();
    });
  });

  describe('worker failure classification', () => {
    const runTwoClaims = async (
      overrides: Record<string, unknown>,
      send: () => Promise<string> = async () => 'ticket-1',
    ) => {
      const encrypted = new PushTokenCrypto(encryptionKey).encrypt(
        'ExponentPushToken[test-device-token]',
      );
      const claim = (id: string) => ({
        id,
        deviceId: 'device-1',
        tokenCiphertext: encrypted.ciphertext,
        tokenIv: encrypted.iv,
        tokenAuthTag: encrypted.authTag,
        title: 'MentalBridge',
        body: 'Nội dung',
        kind: 'APPOINTMENT',
        ownerId: '10000000-0000-4000-8000-000000000001',
        notificationId: '30000000-0000-4000-8000-000000000003',
        actionType: null,
        actionTargetId: null,
        attemptCount: 1,
        appointmentReminder: null,
      });
      const repository = {
        materializeCandidates: vi.fn(async () => 0),
        settleIneligible: vi.fn(),
        claim: vi.fn(async () => [claim('attempt-1'), claim('attempt-2')]),
        isDeliverable: vi.fn(async () => true),
        suppressClaim: vi.fn(),
        accepted: vi.fn(async () => undefined),
        failed: vi.fn(async () => undefined),
        unknown: vi.fn(async () => undefined),
        claimReceipts: vi.fn(async () => []),
        ...overrides,
      };
      const provider = { send: vi.fn(send), getReceipts: vi.fn() };
      await new PushDeliveryWorker(
        {
          ...configuration,
          CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
          CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
        } as ServiceConfiguration,
        repository as never,
        provider,
        { runDue: vi.fn(), authorizeClaim: vi.fn(async () => ({ outcome: 'SEND' })) } as never,
        sendGate,
      ).runOnce();
      return { repository, provider };
    };

    it('retries a claim whose gate query failed before the provider was called', async () => {
      const { repository, provider } = await runTwoClaims({
        isDeliverable: vi
          .fn(async () => true)
          .mockRejectedValueOnce(new Error('connection terminated')),
      });

      expect(repository.failed.mock.calls).toEqual([['attempt-1', 'WORKER_INTERNAL_ERROR', true]]);
      expect(provider.send).toHaveBeenCalledOnce();
      expect(repository.accepted).toHaveBeenCalledWith('attempt-2', 'ticket-1', 900);
    });

    it('records an unknown outcome when the accepted ticket cannot be stored', async () => {
      const { repository } = await runTwoClaims({
        accepted: vi
          .fn(async () => undefined)
          .mockRejectedValueOnce(new Error('connection terminated')),
      });

      expect(repository.unknown.mock.calls).toEqual([['attempt-1', 'PROVIDER_OUTCOME_UNKNOWN']]);
      expect(repository.failed).not.toHaveBeenCalled();
      expect(repository.accepted).toHaveBeenCalledTimes(2);
    });

    it('keeps a definitive provider rejection terminal', async () => {
      const { repository } = await runTwoClaims({}, async () => {
        throw new Error('EXPO_400');
      });

      expect(repository.failed.mock.calls).toEqual([
        ['attempt-1', 'PROVIDER_REJECTED', false],
        ['attempt-2', 'PROVIDER_REJECTED', false],
      ]);
    });

    it('processes the next claim when settling the failed one also fails', async () => {
      const { repository } = await runTwoClaims({
        isDeliverable: vi
          .fn(async () => true)
          .mockRejectedValueOnce(new Error('connection terminated')),
        failed: vi.fn(async () => {
          throw new Error('connection terminated');
        }),
      });

      expect(repository.accepted).toHaveBeenCalledWith('attempt-2', 'ticket-1', 900);
      expect(repository.claimReceipts).toHaveBeenCalledOnce();
    });
  });

  it('invalidates a device when Expo reports DeviceNotRegistered in a receipt', async () => {
    const repository = {
      materializeCandidates: vi.fn(async () => 0),
      settleIneligible: vi.fn(),
      claim: vi.fn(async () => []),
      claimReceipts: vi.fn(async () => [
        {
          id: 'attempt-1',
          deviceId: 'device-1',
          providerTicketId: 'ticket-1',
          receiptAttemptCount: 1,
        },
      ]),
      confirmReceipt: vi.fn(),
      failReceipt: vi.fn(),
      retryReceipt: vi.fn(),
      invalidateDevice: vi.fn(),
    };
    const provider = {
      send: vi.fn(),
      getReceipts: vi.fn(
        async () =>
          new Map([['ticket-1', { status: 'ERROR' as const, code: 'DEVICE_NOT_REGISTERED' }]]),
      ),
    };
    const worker = new PushDeliveryWorker(
      {
        ...configuration,
        CONTENT_PUSH_DELIVERY_ENABLED: true,
        CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
        CONTENT_PUSH_DELIVERY_INTERVAL_MS: 60_000,
        CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
        CONTENT_PUSH_RECEIPT_RETRY_DELAY_SECONDS: 300,
      } as ServiceConfiguration,
      repository as never,
      provider,
      { runDue: vi.fn(), authorizeClaim: vi.fn(async () => ({ outcome: 'SEND' })) } as never,
      sendGate,
    );

    await worker.runOnce();

    expect(repository.invalidateDevice).toHaveBeenCalledWith('device-1');
    expect(repository.failReceipt).toHaveBeenCalledWith('attempt-1', 'DEVICE_NOT_REGISTERED');
    expect(repository.confirmReceipt).not.toHaveBeenCalled();
  });

  it('revalidates a claimed notification before calling the provider', async () => {
    const repository = {
      materializeCandidates: vi.fn(async () => 0),
      settleIneligible: vi.fn(),
      claim: vi.fn(async () => [
        {
          id: 'attempt-1',
          deviceId: 'device-1',
          tokenCiphertext: 'ciphertext',
          tokenIv: 'iv',
          tokenAuthTag: 'tag',
          title: 'MentalBridge',
          body: 'Nội dung',
          kind: 'APPOINTMENT',
          ownerId: '10000000-0000-4000-8000-000000000001',
          timeZone: 'Asia/Ho_Chi_Minh',
          sourceIdentity: 'appointment:1',
          notificationId: 'notification-1',
          actionType: null,
          actionTargetId: null,
          attemptCount: 1,
          appointmentReminder: null,
        },
      ]),
      isDeliverable: vi.fn(async () => false),
      suppressClaim: vi.fn(),
      claimReceipts: vi.fn(async () => []),
    };
    const provider = { send: vi.fn(), getReceipts: vi.fn() };
    const worker = new PushDeliveryWorker(
      {
        ...configuration,
        CONTENT_PUSH_DELIVERY_ENABLED: true,
        CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
        CONTENT_PUSH_DELIVERY_INTERVAL_MS: 60_000,
        CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
        CONTENT_PUSH_RECEIPT_RETRY_DELAY_SECONDS: 300,
      } as ServiceConfiguration,
      repository as never,
      provider,
      { runDue: vi.fn(), authorizeClaim: vi.fn(async () => ({ outcome: 'SEND' })) } as never,
      sendGate,
    );

    await worker.runOnce();

    expect(repository.suppressClaim).toHaveBeenCalledWith('attempt-1', 'NOTIFICATION_UNAVAILABLE');
    expect(provider.send).not.toHaveBeenCalled();
  });

  it('does not call Expo when the appointment starts during Consultation reauthorization', async () => {
    const encrypted = new PushTokenCrypto(encryptionKey).encrypt(
      'ExponentPushToken[appointment-cutoff-race]',
    );
    let current = new Date('2026-10-24T02:59:59.000Z');
    const ownerId = '10000000-0000-4000-8000-000000000001';
    const appointmentId = '20000000-0000-4000-8000-000000000002';
    const scheduledStartAt = new Date('2026-10-24T03:00:00.000Z');
    const reminderService = new AppointmentPushReminderService(
      { CONTENT_PUSH_DELIVERY_ENABLED: true } as never,
      {
        reconcilePushLeases: vi.fn(async () => 0),
        claimPushDue: vi.fn(async () => []),
      } as never,
      {
        get: vi.fn(async () => ({
          notificationsEnabled: true,
          channels: { inApp: true, email: false, push: true },
          contentGroups: {
            journalReminder: true,
            emotionCheckIn: true,
            streakMilestone: true,
            screeningReassessment: true,
            appointmentMessage: true,
            resourceSystem: true,
            communityInteraction: true,
          },
          quietHours: {
            enabled: false,
            start: '22:00',
            end: '07:00',
            timeZone: 'Asia/Ho_Chi_Minh',
          },
          email: {
            cadence: 'DAILY_DIGEST',
            wellbeingDigestEnabled: false,
            resourceRemindersEnabled: false,
            appointmentRemindersEnabled: false,
          },
          version: 1,
          updatedAt: current.toISOString(),
        })),
      } as never,
      {
        get: vi.fn(async () => {
          current = new Date('2026-10-24T03:00:02.000Z');
          return {
            appointmentId,
            ownerAccountId: ownerId,
            version: 4,
            status: 'CONFIRMED',
            scheduledStartAt: scheduledStartAt.toISOString(),
            modality: 'IN_APP_VIDEO' as const,
            eligible: true,
          };
        }),
      },
      { now: () => current },
    );
    const repository = {
      materializeCandidates: vi.fn(async () => 0),
      settleIneligible: vi.fn(),
      claim: vi.fn(async () => [
        {
          id: 'attempt-cutoff-race',
          deviceId: 'device-1',
          tokenCiphertext: encrypted.ciphertext,
          tokenIv: encrypted.iv,
          tokenAuthTag: encrypted.authTag,
          title: 'MentalBridge',
          body: 'Nội dung',
          kind: 'APPOINTMENT',
          ownerId: '10000000-0000-4000-8000-000000000001',
          timeZone: 'Asia/Ho_Chi_Minh',
          sourceIdentity: 'appointment:1',
          notificationId: '30000000-0000-4000-8000-000000000003',
          actionType: 'OPEN_APPOINTMENT',
          actionTargetId: appointmentId,
          attemptCount: 1,
          appointmentReminder: {
            recipientId: ownerId,
            appointmentId,
            appointmentVersion: 4,
            modality: 'IN_APP_VIDEO' as const,
            scheduledStartAt,
          },
        },
      ]),
      isDeliverable: vi.fn(async () => true),
      suppressClaim: vi.fn(),
      claimReceipts: vi.fn(async () => []),
    };
    const provider = { send: vi.fn(), getReceipts: vi.fn() };
    const worker = new PushDeliveryWorker(
      {
        ...configuration,
        CONTENT_PUSH_DELIVERY_ENABLED: true,
        CONTENT_PUSH_DELIVERY_BATCH_SIZE: 10,
        CONTENT_PUSH_DELIVERY_INTERVAL_MS: 60_000,
        CONTENT_PUSH_RECEIPT_INITIAL_DELAY_SECONDS: 900,
        CONTENT_PUSH_RECEIPT_RETRY_DELAY_SECONDS: 300,
      } as ServiceConfiguration,
      repository as never,
      provider,
      reminderService,
      sendGate,
    );

    await worker.runOnce();

    expect(repository.suppressClaim).toHaveBeenCalledWith(
      'attempt-cutoff-race',
      'APPOINTMENT_STARTED',
    );
    expect(provider.send).not.toHaveBeenCalled();
  });
});
