import { randomUUID } from 'node:crypto';

import { HttpStatus } from '@nestjs/common';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import type { ConversationEvidence } from '../../src/conversations/conversation-evidence.js';
import type { ConversationRepository } from '../../src/conversations/conversation.repository.js';
import type { ConversationEligibility } from '../../src/conversations/conversation-eligibility.js';
import { ApplicationException } from '../../src/http/application.exception.js';
import { MessageEncryptionService } from '../../src/messages/message-encryption.service.js';
import type { MessageRepository } from '../../src/messages/message.repository.js';
import { MessageService } from '../../src/messages/message.service.js';
import type { StoredMessage } from '../../src/messages/message.types.js';
import { createMetrics } from '../../src/observability/metrics.js';
import type { PresenceService } from '../../src/presence/presence.service.js';
import type { SocketCredentialService } from '../../src/security/socket-credential.service.js';
import { RealtimeGateway } from '../../src/websocket/realtime.gateway.js';
import { testConfiguration } from '../fixtures/test-configuration.js';

const accountId = randomUUID();
const configuration = testConfiguration('unused-public-key');

describe('Realtime gateway commands', () => {
  const record = vi.fn<ConversationEvidence['record']>();
  const heartbeat = vi.fn<PresenceService['heartbeat']>();
  const roomEmit = vi.fn<(event: string, payload: unknown) => void>();
  let stored: StoredMessage | undefined;
  let gateway: RealtimeGateway;
  let socket: Parameters<RealtimeGateway['command']>[0];

  beforeEach(() => {
    record.mockReset().mockResolvedValue(undefined);
    heartbeat.mockReset().mockResolvedValue('connected');
    roomEmit.mockReset();
    stored = undefined;
    const metrics = createMetrics(configuration);
    const messages = new MessageService(
      {
        insert: (message: StoredMessage) => {
          const duplicate = stored !== undefined;
          stored ??= message;
          return Promise.resolve({ message: stored, duplicate });
        },
      } as MessageRepository,
      {
        bind: () => Promise.resolve(),
        recordMessage: () => Promise.resolve(),
      } as unknown as ConversationRepository,
      new MessageEncryptionService(configuration),
      { check: () => Promise.resolve({}) } as unknown as ConversationEligibility,
      { record },
      metrics,
    );
    gateway = new RealtimeGateway(
      {} as SocketCredentialService,
      { heartbeat } as unknown as PresenceService,
      messages,
      configuration,
      metrics,
    );
    Object.assign(gateway, { server: { to: () => ({ emit: roomEmit }) } });
    socket = {
      id: randomUUID(),
      data: {
        principal: {
          accountId,
          role: 'USER',
          tokenId: randomUUID(),
          expiresAtEpochSeconds: Math.floor(Date.now() / 1000) + 60,
        },
        bearerToken: 'synthetic-identity-bearer',
      },
      join: () => Promise.resolve(),
    } as unknown as typeof socket;
  });

  const command = (commandType: string, payload: object) =>
    gateway.command(socket, {
      schemaVersion: 1,
      commandId: randomUUID(),
      commandType,
      correlationId: randomUUID(),
      sentAt: new Date().toISOString(),
      payload,
    });
  const rejectedEvidence = (code: string) =>
    new ApplicationException(HttpStatus.CONFLICT, code, 'Conversation evidence was not accepted');
  const presenceConversations = () =>
    record.mock.calls
      .filter(([, , input]) => input.type === 'PRESENCE_INTERVAL')
      .map(([, conversationId]) => conversationId);
  const checkIn = async (...conversationIds: string[]) => {
    for (const conversationId of conversationIds)
      await command('conversation.check-in', { conversationId });
    await new Promise((resolve) => setTimeout(resolve, 5));
  };

  it('accepts a heartbeat before the start and still records the other conversations', async () => {
    const early = randomUUID();
    const active = randomUUID();
    await checkIn(early, active);
    record.mockImplementation((_bearer, conversationId) =>
      conversationId === early
        ? Promise.reject(rejectedEvidence('EVIDENCE_OCCURRED_OUTSIDE_WINDOW'))
        : Promise.resolve(),
    );

    await expect(command('presence.heartbeat', {})).resolves.toMatchObject({
      status: 'accepted',
      liveDelivery: 'not_applicable',
    });
    expect(presenceConversations()).toEqual([early, active]);
  });

  it('still fails a heartbeat for any other evidence rejection', async () => {
    await checkIn(randomUUID());
    record.mockRejectedValue(rejectedEvidence('EVIDENCE_WINDOW_CLOSED'));

    await expect(command('presence.heartbeat', {})).resolves.toMatchObject({
      code: 'EVIDENCE_WINDOW_CLOSED',
    });
  });

  it('broadcasts a stored message when the retry after an evidence failure succeeds', async () => {
    const message = {
      conversationId: randomUUID(),
      clientMessageId: randomUUID(),
      type: 'TEXT',
      content: 'synthetic message',
    };
    record.mockRejectedValueOnce(
      new ApplicationException(503, 'CHAT_EVIDENCE_UNAVAILABLE', 'Unavailable', true),
    );
    await expect(command('message.send', message)).resolves.toMatchObject({
      code: 'CHAT_EVIDENCE_UNAVAILABLE',
      retryable: true,
    });
    expect(roomEmit).not.toHaveBeenCalled();

    const acknowledgement = await command('message.send', message);

    expect(acknowledgement).toMatchObject({ status: 'duplicate' });
    expect(roomEmit).toHaveBeenCalledExactlyOnceWith(
      'realtime.event',
      expect.objectContaining({
        eventType: 'message.created',
        payload: expect.objectContaining({
          ...message,
          messageId: acknowledgement.messageId,
          state: 'VISIBLE',
        }) as unknown,
      }),
    );
  });

  it('does not broadcast a retried message that was deleted in the meantime', async () => {
    const message = {
      conversationId: randomUUID(),
      clientMessageId: randomUUID(),
      type: 'TEXT',
      content: 'synthetic message',
    };
    await command('message.send', message);
    roomEmit.mockReset();
    if (stored) stored = { ...stored, deletedAt: new Date() };

    await expect(command('message.send', message)).resolves.toMatchObject({ status: 'duplicate' });
    expect(roomEmit).not.toHaveBeenCalled();
  });
});
