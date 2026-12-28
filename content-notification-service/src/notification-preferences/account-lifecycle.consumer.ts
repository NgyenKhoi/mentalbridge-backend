import {
  Inject,
  Injectable,
  Logger,
  type OnApplicationShutdown,
  type OnModuleInit,
} from '@nestjs/common';
import { createHash } from 'node:crypto';
import { Kafka, logLevel, type Consumer, type Producer } from 'kafkajs';
import { z } from 'zod';

import {
  CONFIGURATION_TOKEN,
  NOTIFICATION_PREFERENCE_SERVICE_TOKEN,
} from '../application.tokens.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import type { NotificationPreferenceService } from './notification-preference.service.js';
import {
  UserNotificationDedupeConflictError,
  UserNotificationRepository,
} from '../user-notifications/user-notification.repository.js';
import {
  IdentityUserNotificationFactSchema,
  type IdentityUserNotificationFact,
  type UserNotificationProjection,
} from '../user-notifications/user-notification.types.js';

export const ACCOUNT_LIFECYCLE_TOPIC = 'mentalbridge.identity.account-lifecycle.v1';
export const ACCOUNT_PREFERENCE_DEAD_LETTER_TOPIC =
  'mentalbridge.content-notification.account-preference-dead-letter.v1';

const ACCOUNT_LIFECYCLE_GROUP = 'content-notification-account-preferences-v1';
const MAX_HANDLER_ATTEMPTS = 3;

class AccountLifecyclePersistenceUnavailableError extends Error {
  readonly retriable = true;

  constructor() {
    super('Account lifecycle persistence is unavailable');
    this.name = 'AccountLifecyclePersistenceUnavailableError';
  }
}

const AccountRegisteredEventSchema = z
  .object({
    messageId: z.uuid(),
    messageType: z.literal('identity.account.registered'),
    occurredAt: z.iso.datetime({ offset: true }),
    producer: z.literal('identity-service'),
    schemaVersion: z.literal('1.0'),
    correlationId: z.uuid(),
    aggregateId: z.uuid(),
    aggregateVersion: z.number().int().nonnegative(),
    payload: z
      .object({
        accountId: z.uuid(),
        actorType: z.enum(['USER', 'SPECIALIST']),
        status: z.literal('PENDING_EMAIL_VERIFICATION'),
      })
      .strict(),
  })
  .strict();

export type AccountRegisteredEvent = z.infer<typeof AccountRegisteredEventSchema>;
type AccountLifecycleEvent = AccountRegisteredEvent | IdentityUserNotificationFact;

const wait = (milliseconds: number): Promise<void> =>
  new Promise((resolve) => setTimeout(resolve, milliseconds));

@Injectable()
export class AccountLifecycleProjector {
  constructor(
    @Inject(NOTIFICATION_PREFERENCE_SERVICE_TOKEN)
    private readonly preferences: NotificationPreferenceService,
    private readonly notifications: UserNotificationRepository,
  ) {}

  async project(event: AccountLifecycleEvent): Promise<void> {
    if (event.messageType === 'identity.account.registered') {
      await this.preferences.initializeForAccount(event.payload.accountId, event.payload.actorType);
      return;
    }
    if (event.payload.actorType !== 'USER') return;
    const activated = event.payload.factType === 'ACCOUNT_ACTIVATED';
    const projection: UserNotificationProjection = {
      sourceIdentity: `${event.payload.factType}:${event.aggregateId}:${String(event.aggregateVersion)}`,
      ownerId: event.payload.recipientId,
      kind: 'ACCOUNT_STATUS',
      title: activated ? 'Tài khoản đã sẵn sàng' : 'Tài khoản đã được khôi phục',
      body: activated
        ? 'Tài khoản MentalBridge của bạn đã được kích hoạt.'
        : 'Bạn có thể tiếp tục sử dụng tài khoản MentalBridge.',
      occurredAt: event.payload.availableAt,
      preferenceGroup: 'RESOURCE_SYSTEM',
      source: 'IDENTITY_USER_NOTIFICATION_V1',
      actionType: null,
      actionTargetId: null,
    };
    const fingerprint = createHash('sha256')
      .update(
        JSON.stringify({
          recipientId: event.payload.recipientId,
          actorType: event.payload.actorType,
          factType: event.payload.factType,
          aggregateVersion: event.aggregateVersion,
          availableAt: event.payload.availableAt,
        }),
      )
      .digest('hex');
    await this.notifications.materialize(projection, fingerprint);
  }
}

@Injectable()
export class AccountLifecycleConsumer implements OnModuleInit, OnApplicationShutdown {
  private readonly logger = new Logger(AccountLifecycleConsumer.name);
  private consumer?: Consumer;
  private deadLetters?: Producer;
  private runPromise?: Promise<void>;

  constructor(
    @Inject(CONFIGURATION_TOKEN)
    private readonly configuration: ServiceConfiguration,
    private readonly projector: AccountLifecycleProjector,
  ) {}

  async onModuleInit(): Promise<void> {
    if (this.configuration.CONTENT_ACCOUNT_LIFECYCLE_CONSUMER_ENABLED !== 'true') return;
    const bootstrapServers = this.configuration.KAFKA_BOOTSTRAP_SERVERS;
    if (!bootstrapServers) throw new Error('Kafka bootstrap servers are required');

    const kafka = new Kafka({
      clientId: 'content-notification-service',
      brokers: bootstrapServers
        .split(',')
        .map((broker) => broker.trim())
        .filter(Boolean),
      logLevel: logLevel.NOTHING,
    });
    this.consumer = kafka.consumer({
      groupId: ACCOUNT_LIFECYCLE_GROUP,
      retry: { initialRetryTime: 1000, maxRetryTime: 30_000, retries: 5 },
    });
    this.consumer.on(this.consumer.events.CRASH, ({ payload }) => {
      this.logger.error(
        `Account lifecycle consumer crashed (${payload.error.name}), restart=${String(payload.restart)}`,
      );
    });
    this.deadLetters = kafka.producer({ allowAutoTopicCreation: false, idempotent: true });
    await Promise.all([this.consumer.connect(), this.deadLetters.connect()]);
    await this.consumer.subscribe({ topic: ACCOUNT_LIFECYCLE_TOPIC, fromBeginning: true });
    this.runPromise = this.consumer.run({
      eachMessage: async ({ topic, partition, message }) => {
        await this.handle(topic, partition, message.offset, message.key, message.value);
      },
    });
    void this.runPromise.catch(() => {
      this.logger.error('Account lifecycle consumer stopped unexpectedly');
    });
  }

  async onApplicationShutdown(): Promise<void> {
    if (this.consumer) await this.consumer.disconnect();
    if (this.deadLetters) await this.deadLetters.disconnect();
  }

  async handle(
    topic: string,
    partition: number,
    offset: string,
    key: Buffer | null,
    value: Buffer | null,
  ): Promise<void> {
    let parsed: unknown;
    try {
      parsed = JSON.parse(value?.toString('utf8') ?? '');
    } catch {
      await this.deadLetter(topic, partition, offset, key, value, 'INVALID_JSON');
      return;
    }

    if (!parsed || typeof parsed !== 'object' || !('messageType' in parsed)) {
      return;
    }
    if (
      parsed.messageType !== 'identity.account.registered' &&
      parsed.messageType !== 'identity.user-notification.fact'
    )
      return;

    const validated =
      parsed.messageType === 'identity.account.registered'
        ? AccountRegisteredEventSchema.safeParse(parsed)
        : IdentityUserNotificationFactSchema.safeParse(parsed);
    if (!validated.success) {
      await this.deadLetter(topic, partition, offset, key, value, 'INVALID_EVENT');
      return;
    }

    for (let attempt = 1; attempt <= MAX_HANDLER_ATTEMPTS; attempt += 1) {
      try {
        await this.projector.project(validated.data);
        return;
      } catch (error) {
        if (error instanceof UserNotificationDedupeConflictError) {
          await this.deadLetter(topic, partition, offset, key, value, 'INVALID_EVENT');
          return;
        }
        if (attempt < MAX_HANDLER_ATTEMPTS) {
          await wait(100 * 2 ** (attempt - 1));
          continue;
        }
      }
    }
    throw new AccountLifecyclePersistenceUnavailableError();
  }

  private async deadLetter(
    sourceTopic: string,
    partition: number,
    offset: string,
    key: Buffer | null,
    value: Buffer | null,
    errorCode: 'INVALID_JSON' | 'INVALID_EVENT',
  ): Promise<void> {
    if (!this.deadLetters) throw new Error('Account lifecycle dead-letter producer is unavailable');
    const digest = createHash('sha256')
      .update(value ?? Buffer.alloc(0))
      .digest('hex');
    await this.deadLetters.send({
      topic: ACCOUNT_PREFERENCE_DEAD_LETTER_TOPIC,
      acks: -1,
      messages: [
        {
          key,
          value: JSON.stringify({
            schemaVersion: '1.0',
            failedAt: new Date().toISOString(),
            sourceTopic,
            sourcePartition: partition,
            sourceOffset: offset,
            sourceMessageDigest: digest,
            errorCode,
          }),
        },
      ],
    });
  }
}
