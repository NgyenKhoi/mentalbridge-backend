import { Logger } from '@nestjs/common';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { AppointmentStatusConsumer } from '../appointment-reminders/appointment-status.consumer.js';
import { CommunityInteractionConsumer } from '../community-notifications/community-interaction.consumer.js';
import { CommunityNoticeConsumer } from '../community-notifications/community-notice.consumer.js';
import { AccountLifecycleConsumer } from '../notification-preferences/account-lifecycle.consumer.js';
import { CareUserNotificationConsumer } from '../user-notifications/care-user-notification.consumer.js';

const broker = vi.hoisted(() => ({ on: vi.fn() }));

vi.mock('kafkajs', () => ({
  logLevel: { NOTHING: 0 },
  Kafka: class {
    consumer() {
      return {
        events: { CRASH: 'consumer.crash' },
        on: broker.on,
        connect: async () => {},
        subscribe: async () => {},
        run: async () => {},
        disconnect: async () => {},
      };
    }
    producer() {
      return { connect: async () => {}, send: async () => [], disconnect: async () => {} };
    }
  },
}));

const configuration = {
  KAFKA_BOOTSTRAP_SERVERS: 'kafka.test:9092',
  CONTENT_ACCOUNT_LIFECYCLE_CONSUMER_ENABLED: 'true',
  CONTENT_APPOINTMENT_CONSUMER_ENABLED: true,
  CONTENT_CARE_USER_NOTIFICATION_CONSUMER_ENABLED: true,
  CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED: true,
  CONTENT_COMMUNITY_NOTICE_CONSUMER_ENABLED: true,
} as never;

afterEach(() => {
  vi.restoreAllMocks();
  broker.on.mockReset();
});

describe('Kafka consumer crash reporting', () => {
  it.each([
    ['Account lifecycle consumer', () => new AccountLifecycleConsumer(configuration, {} as never)],
    [
      'Appointment status consumer',
      () => new AppointmentStatusConsumer(configuration, {} as never),
    ],
    [
      'Care user notification consumer',
      () => new CareUserNotificationConsumer(configuration, {} as never, {} as never),
    ],
    [
      'Community interaction consumer',
      () => new CommunityInteractionConsumer(configuration, {} as never, {} as never),
    ],
    [
      'Community notice consumer',
      () => new CommunityNoticeConsumer(configuration, {} as never, {} as never),
    ],
  ])('logs a crash of the %s by error name only', async (name, create) => {
    const error = vi.spyOn(Logger.prototype, 'error').mockImplementation(() => undefined);
    await create().onModuleInit();

    const crash = broker.on.mock.calls.find(([event]) => event === 'consumer.crash')?.[1] as
      ((event: unknown) => void) | undefined;
    crash?.({ payload: { error: new TypeError('private broker detail'), restart: true } });

    expect(error).toHaveBeenCalledWith(`${name} crashed (TypeError), restart=true`);
  });
});
