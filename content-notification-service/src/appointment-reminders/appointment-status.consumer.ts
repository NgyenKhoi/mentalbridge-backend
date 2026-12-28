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
  APPOINTMENT_REMINDER_REPOSITORY_TOKEN,
  CONFIGURATION_TOKEN,
  REMINDER_CLOCK_TOKEN,
} from '../application.tokens.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import type { ReminderClock } from '../reminders/reminder-materialization.service.js';
import type { AppointmentReminderRepository } from './appointment-reminder.repository.js';
import type { AppointmentStatusChangedEvent } from './appointment-reminder.types.js';
import {
  SpecialistAppointmentNotificationDedupeConflictError,
  SpecialistAppointmentNotificationRepository,
} from './specialist-appointment-notification.repository.js';
import {
  UserAppointmentNotificationDedupeConflictError,
  UserAppointmentNotificationOwnerMismatchError,
  UserAppointmentNotificationRepository,
} from './user-appointment-notification.repository.js';

export const APPOINTMENT_STATUS_TOPIC = 'mentalbridge.consultation.appointment-status.v1';

const PayloadV1Schema = z
  .object({
    appointmentId: z.uuid(),
    ownerAccountId: z.uuid(),
    status: z.enum([
      'REQUESTED',
      'CONFIRMED',
      'REJECTED',
      'EXPIRED',
      'CANCELLED',
      'IN_PROGRESS',
      'SESSION_ENDED',
      'COMPLETED',
      'USER_NO_SHOW',
      'SPECIALIST_NO_SHOW',
      'DISPUTED',
    ]),
    scheduledStartAt: z.iso.datetime({ offset: true }),
    modality: z.enum(['IN_APP_CHAT', 'IN_APP_VIDEO']),
    replacesAppointmentId: z.uuid().nullable(),
  })
  .strict();

const EnvelopeSchema = z.object({
  messageId: z.uuid(),
  messageType: z.literal('consultation.appointment.status-changed'),
  occurredAt: z.iso.datetime({ offset: true }),
  producer: z.literal('consultation-service'),
  correlationId: z.uuid(),
  aggregateId: z.uuid(),
  aggregateVersion: z.number().int().nonnegative(),
});

const EventSchema = z.discriminatedUnion('schemaVersion', [
  EnvelopeSchema.extend({
    schemaVersion: z.literal('1.0'),
    payload: PayloadV1Schema,
  }).strict(),
  EnvelopeSchema.extend({
    schemaVersion: z.literal('2.0'),
    payload: PayloadV1Schema.extend({
      specialistAccountId: z.uuid(),
      cancellationActorRole: z.enum(['SPECIALIST']).nullable().optional(),
    }).strict(),
  }).strict(),
]);

const EventEnvelopeSchema = z.object({ messageType: z.string() });

@Injectable()
export class AppointmentStatusProjector {
  constructor(
    @Inject(APPOINTMENT_REMINDER_REPOSITORY_TOKEN)
    private readonly repository: AppointmentReminderRepository,
    @Inject(REMINDER_CLOCK_TOKEN) private readonly clock: ReminderClock,
    private readonly specialistNotifications: SpecialistAppointmentNotificationRepository,
    private readonly userNotifications: UserAppointmentNotificationRepository,
  ) {}

  async project(value: unknown): Promise<void> {
    const event = EventSchema.parse(value) as AppointmentStatusChangedEvent;
    if (event.aggregateId !== event.payload.appointmentId)
      throw new Error('Appointment aggregate identity mismatch');
    await this.repository.apply(event, this.clock.now());
    if (event.schemaVersion === '2.0') {
      await this.specialistNotifications.materialize(event);
      await this.userNotifications.materialize(event);
    }
  }
}

@Injectable()
export class AppointmentStatusConsumer implements OnModuleInit, OnApplicationShutdown {
  private readonly logger = new Logger(AppointmentStatusConsumer.name);
  private consumer?: Consumer;
  private deadLetters?: Producer;

  constructor(
    @Inject(CONFIGURATION_TOKEN) private readonly configuration: ServiceConfiguration,
    private readonly projector: AppointmentStatusProjector,
  ) {}

  async onModuleInit(): Promise<void> {
    if (!this.configuration.CONTENT_APPOINTMENT_CONSUMER_ENABLED) return;
    const brokers =
      this.configuration.KAFKA_BOOTSTRAP_SERVERS?.split(',')
        .map((value) => value.trim())
        .filter(Boolean) ?? [];
    const kafka = new Kafka({
      clientId: 'content-notification-service',
      brokers,
      logLevel: logLevel.NOTHING,
    });
    this.consumer = kafka.consumer({ groupId: 'content-notification-appointment-reminders-v1' });
    this.consumer.on(this.consumer.events.CRASH, ({ payload }) => {
      this.logger.error(
        `Appointment status consumer crashed (${payload.error.name}), restart=${String(payload.restart)}`,
      );
    });
    this.deadLetters = kafka.producer({ allowAutoTopicCreation: false, idempotent: true });
    await Promise.all([this.consumer.connect(), this.deadLetters.connect()]);
    await this.consumer.subscribe({ topic: APPOINTMENT_STATUS_TOPIC, fromBeginning: true });
    void this.consumer
      .run({
        eachMessage: async ({ topic, partition, message }) => {
          await this.handle(topic, partition, message.offset, message.key, message.value);
        },
      })
      .catch(() => {
        this.logger.error('Appointment status consumer stopped unexpectedly');
      });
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
    const envelope = EventEnvelopeSchema.safeParse(parsed);
    if (
      !envelope.success ||
      envelope.data.messageType !== 'consultation.appointment.status-changed'
    )
      return;
    const event = EventSchema.safeParse(parsed);
    if (!event.success || event.data.aggregateId !== event.data.payload.appointmentId) {
      await this.deadLetter(topic, partition, offset, key, value, 'INVALID_EVENT');
      return;
    }
    try {
      await this.projector.project(event.data);
    } catch (error) {
      if (
        !(error instanceof SpecialistAppointmentNotificationDedupeConflictError) &&
        !(error instanceof UserAppointmentNotificationDedupeConflictError) &&
        !(error instanceof UserAppointmentNotificationOwnerMismatchError)
      )
        throw error;
      await this.deadLetter(topic, partition, offset, key, value, 'INVALID_EVENT');
    }
  }

  async onApplicationShutdown(): Promise<void> {
    if (this.consumer) await this.consumer.disconnect();
    if (this.deadLetters) await this.deadLetters.disconnect();
  }

  private async deadLetter(
    sourceTopic: string,
    partition: number,
    offset: string,
    key: Buffer | null,
    value: Buffer | null,
    errorCode: 'INVALID_JSON' | 'INVALID_EVENT',
  ): Promise<void> {
    if (!this.deadLetters)
      throw new Error('Appointment status dead-letter producer is unavailable');
    await this.deadLetters.send({
      topic: this.configuration.CONTENT_APPOINTMENT_DEAD_LETTER_TOPIC,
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
            sourceMessageDigest: createHash('sha256')
              .update(value ?? Buffer.alloc(0))
              .digest('hex'),
            errorCode,
          }),
        },
      ],
    });
  }
}
