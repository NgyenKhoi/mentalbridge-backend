import { readFile } from 'node:fs/promises';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import {
  APPOINTMENT_STATUS_TOPIC,
  AppointmentStatusConsumer,
  AppointmentStatusProjector,
} from '../appointment-reminders/appointment-status.consumer.js';
import { SpecialistAppointmentNotificationDedupeConflictError } from '../appointment-reminders/specialist-appointment-notification.repository.js';
import {
  UserAppointmentNotificationDedupeConflictError,
  UserAppointmentNotificationOwnerMismatchError,
  UserAppointmentNotificationRepository,
} from '../appointment-reminders/user-appointment-notification.repository.js';

const DEAD_LETTER_TOPIC = 'mentalbridge.content-notification.appointment-status-dead-letter.v1';

const broker = vi.hoisted(() => ({ send: vi.fn().mockResolvedValue([]) }));

vi.mock('kafkajs', () => ({
  logLevel: { NOTHING: 0 },
  Kafka: class {
    consumer() {
      return {
        events: { CRASH: 'consumer.crash' },
        on: () => {},
        connect: async () => {},
        subscribe: async () => {},
        run: async () => {},
        disconnect: async () => {},
      };
    }
    producer() {
      return { connect: async () => {}, send: broker.send, disconnect: async () => {} };
    }
  },
}));

const event = {
  messageId: '25000000-0000-4000-8000-000000000001',
  messageType: 'consultation.appointment.status-changed',
  occurredAt: '2029-01-01T00:00:00.000Z',
  producer: 'consultation-service',
  schemaVersion: '2.0',
  correlationId: '25000000-0000-4000-8000-000000000002',
  aggregateId: '25000000-0000-4000-8000-000000000003',
  aggregateVersion: 1,
  payload: {
    appointmentId: '25000000-0000-4000-8000-000000000003',
    ownerAccountId: '25000000-0000-4000-8000-000000000004',
    specialistAccountId: '25000000-0000-4000-8000-000000000005',
    status: 'CONFIRMED',
    scheduledStartAt: '2030-01-02T03:00:00.000Z',
    modality: 'IN_APP_CHAT',
    replacesAppointmentId: null,
  },
};

async function harness() {
  const apply = vi.fn().mockResolvedValue(undefined);
  const materialize = vi.fn().mockResolvedValue(undefined);
  const materializeUser = vi.fn().mockResolvedValue(undefined);
  const projector = new AppointmentStatusProjector(
    { apply } as never,
    { now: () => new Date('2029-01-01T00:00:00.000Z') } as never,
    { materialize } as never,
    { materialize: materializeUser } as never,
  );
  const consumer = new AppointmentStatusConsumer(
    {
      CONTENT_APPOINTMENT_CONSUMER_ENABLED: true,
      CONTENT_APPOINTMENT_DEAD_LETTER_TOPIC: DEAD_LETTER_TOPIC,
      KAFKA_BOOTSTRAP_SERVERS: 'kafka.test:9092',
    } as never,
    projector,
  );
  await consumer.onModuleInit();
  const handle = (value: Buffer) =>
    consumer.handle(APPOINTMENT_STATUS_TOPIC, 2, '41', Buffer.from(event.aggregateId), value);
  return { apply, materialize, materializeUser, handle };
}

const parked = () =>
  broker.send.mock.calls.map(
    ([record]) => JSON.parse(record.messages[0].value) as { errorCode: string },
  );

describe('appointment status consumer', () => {
  beforeEach(() => {
    broker.send.mockClear();
  });

  it('projects a valid v2 event to reminder and specialist notification state', async () => {
    const { apply, materialize, materializeUser, handle } = await harness();
    await handle(Buffer.from(JSON.stringify(event)));
    expect(apply).toHaveBeenCalledOnce();
    expect(apply).toHaveBeenCalledWith(event, new Date('2029-01-01T00:00:00.000Z'));
    expect(materialize).toHaveBeenCalledWith(event);
    expect(materializeUser).toHaveBeenCalledWith(event);
  });

  it('passes a specialist cancellation actor through to user materialization', async () => {
    const { materializeUser, handle } = await harness();
    const cancelled = {
      ...event,
      payload: { ...event.payload, status: 'CANCELLED', cancellationActorRole: 'SPECIALIST' },
    };
    await handle(Buffer.from(JSON.stringify(cancelled)));
    expect(materializeUser).toHaveBeenCalledWith(cancelled);
  });

  it('accepts historical v1 replay for reminders without creating a specialist notification', async () => {
    const { specialistAccountId: _specialistAccountId, ...historicalPayload } = event.payload;
    const historical = { ...event, schemaVersion: '1.0', payload: historicalPayload };
    const { apply, materialize, handle } = await harness();

    await handle(Buffer.from(JSON.stringify(historical)));

    expect(apply).toHaveBeenCalledWith(historical, new Date('2029-01-01T00:00:00.000Z'));
    expect(materialize).not.toHaveBeenCalled();
  });

  it('keeps the accepted v1 and v2 events inside the canonical Consultation schemas', async () => {
    const validate = async (version: string, value: unknown) => {
      const ajv = new Ajv2020({ strict: true });
      addFormats(ajv);
      const schema = JSON.parse(
        await readFile(
          new URL(
            `../../../contracts/events/consultation/appointment-status-changed-${version}.schema.json`,
            import.meta.url,
          ),
          'utf8',
        ),
      ) as object;
      expect(ajv.validate(schema, value), JSON.stringify(ajv.errors)).toBe(true);
    };
    const { specialistAccountId: _specialistAccountId, ...historicalPayload } = event.payload;
    await validate('v2', event);
    await validate('v2', {
      ...event,
      payload: { ...event.payload, status: 'CANCELLED', cancellationActorRole: 'SPECIALIST' },
    });
    await validate('v1', { ...event, schemaVersion: '1.0', payload: historicalPayload });
  });

  it('parks malformed and mismatched events without changing reminder state', async () => {
    const { apply, materialize, handle } = await harness();
    await handle(Buffer.from('{'));
    await handle(Buffer.from(JSON.stringify({ ...event, schemaVersion: '3.0' })));
    await handle(
      Buffer.from(
        JSON.stringify({
          ...event,
          schemaVersion: '1.0',
          payload: event.payload,
        }),
      ),
    );
    await handle(Buffer.from(JSON.stringify({ ...event, aggregateId: event.messageId })));
    await handle(
      Buffer.from(
        JSON.stringify({
          ...event,
          payload: { ...event.payload, specialistAccountId: 'invalid-specialist-id' },
        }),
      ),
    );
    expect(apply).not.toHaveBeenCalled();
    expect(materialize).not.toHaveBeenCalled();
    expect(parked().map((item) => item.errorCode)).toEqual([
      'INVALID_JSON',
      'INVALID_EVENT',
      'INVALID_EVENT',
      'INVALID_EVENT',
      'INVALID_EVENT',
    ]);
  });

  it.each([
    [
      'specialist replay conflict',
      'materialize',
      SpecialistAppointmentNotificationDedupeConflictError,
    ],
    ['user replay conflict', 'materializeUser', UserAppointmentNotificationDedupeConflictError],
    ['owner mismatch', 'materializeUser', UserAppointmentNotificationOwnerMismatchError],
  ] as const)(
    'parks a permanent %s so the partition keeps moving',
    async (_name, step, Failure) => {
      const subject = await harness();
      subject[step].mockRejectedValue(new Failure());

      await subject.handle(Buffer.from(JSON.stringify(event)));

      expect(broker.send).toHaveBeenCalledOnce();
      const [record] = broker.send.mock.calls[0];
      expect(record).toMatchObject({ topic: DEAD_LETTER_TOPIC, acks: -1 });
      const [deadLetter] = parked();
      expect(deadLetter).toMatchObject({
        schemaVersion: '1.0',
        sourceTopic: APPOINTMENT_STATUS_TOPIC,
        sourcePartition: 2,
        sourceOffset: '41',
        errorCode: 'INVALID_EVENT',
      });
      expect(JSON.stringify(deadLetter)).not.toContain(event.payload.ownerAccountId);
      const schema = JSON.parse(
        await readFile(
          new URL(
            '../../../contracts/events/content/appointment-status-dead-letter-v1.schema.json',
            import.meta.url,
          ),
          'utf8',
        ),
      ) as object;
      const ajv = new Ajv2020({ strict: true });
      addFormats(ajv);
      expect(ajv.validate(schema, deadLetter)).toBe(true);
    },
  );

  it('reports an account whose preference row belongs to a specialist as an owner mismatch', async () => {
    const query = vi.fn().mockResolvedValue({ rows: [] });
    const repository = new UserAppointmentNotificationRepository({
      withTransaction: (operation: (client: { query: typeof query }) => unknown) =>
        operation({ query }),
    } as never);

    await expect(repository.materialize(event as never)).rejects.toBeInstanceOf(
      UserAppointmentNotificationOwnerMismatchError,
    );
  });

  it('propagates a temporary persistence failure so the event is not acknowledged', async () => {
    const { apply, handle } = await harness();
    apply.mockRejectedValueOnce(new Error('database unavailable'));
    await expect(handle(Buffer.from(JSON.stringify(event)))).rejects.toThrow(
      'database unavailable',
    );
    expect(broker.send).not.toHaveBeenCalled();
  });

  it('propagates specialist inbox/outbox storage failure for transport retry', async () => {
    const { apply, materialize, handle } = await harness();
    materialize.mockRejectedValueOnce(new Error('synthetic live outbox failure'));
    await expect(handle(Buffer.from(JSON.stringify(event)))).rejects.toThrow(
      'synthetic live outbox failure',
    );
    expect(apply).toHaveBeenCalledOnce();
    expect(materialize).toHaveBeenCalledOnce();
  });
});
