import {
  Inject,
  Injectable,
  Logger,
  type OnApplicationShutdown,
  type OnModuleInit,
} from '@nestjs/common';
import { createHash } from 'node:crypto';
import { Kafka, logLevel, type Consumer, type Producer } from 'kafkajs';

import {
  COMMUNITY_INTERACTION_DEAD_LETTER_PUBLISHER_TOKEN,
  CONFIGURATION_TOKEN,
} from '../application.tokens.js';
import type { ServiceConfiguration } from '../configuration/configuration.js';
import {
  CommunityNotificationJobs,
  CommunityNoticeIdentityConflict,
} from './community-notification.jobs.js';
import {
  COMMUNITY_INTERACTION_DEAD_LETTER_TOPIC,
  COMMUNITY_INTERACTION_TOPIC,
  CommunityInteractionEventSchema,
  REPORT_NOTICE_KINDS,
  isReportNotice,
  type CommunityInteractionDeadLetter,
  type CommunityInteractionDeadLetterPublisher,
  type CommunityInteractionEvent,
  type CommunityNotificationProjection,
} from './community-interaction.types.js';

const COMMUNITY_INTERACTION_GROUP = 'content-notification-community-interactions-v1';
const MAX_PROJECTION_ATTEMPTS = 3;
const REPORT_NOTICE_COPY: Record<
  (typeof REPORT_NOTICE_KINDS)[number],
  Readonly<{ title: string; body: string }>
> = {
  REPORT_RECEIVED: {
    title: 'Đã nhận báo cáo của bạn',
    body: 'Cảm ơn bạn đã báo cáo. Đội ngũ kiểm duyệt sẽ xem xét nội dung này theo Quy tắc cộng đồng.',
  },
  REPORT_ACTIONED: {
    title: 'Báo cáo của bạn đã được xử lý',
    body: 'Nội dung bạn báo cáo đã được gỡ hoặc hạn chế vì chưa phù hợp với Quy tắc cộng đồng.',
  },
  REPORT_DISMISSED: {
    title: 'Báo cáo của bạn đã được xem xét',
    body: 'Đội ngũ kiểm duyệt chưa thấy nội dung này vi phạm Quy tắc cộng đồng nên vẫn giữ lại.',
  },
};
const POST_REACTION_COPY: Record<
  Exclude<
    CommunityInteractionEvent['interactionKind'],
    'COMMENT' | 'REPLY' | 'POST_REMOVED' | (typeof REPORT_NOTICE_KINDS)[number]
  >,
  string
> = {
  SUPPORT: 'Một thành viên đã gửi sự ủng hộ tới chia sẻ của bạn.',
  RELATE: 'Một thành viên cảm thấy đồng điệu với chia sẻ của bạn.',
  THANK_YOU: 'Một thành viên đã gửi lời cảm ơn tới chia sẻ của bạn.',
  LIKE: 'Một thành viên đã thích chia sẻ của bạn.',
  EMPATHY: 'Một thành viên đã bày tỏ sự đồng cảm với chia sẻ của bạn.',
  CHEER: 'Một thành viên đã gửi lời động viên tới chia sẻ của bạn.',
  GROWTH: 'Một thành viên đã chọn “Đang lớn lên” cho chia sẻ của bạn.',
};

const wait = (milliseconds: number): Promise<void> =>
  new Promise((resolve) => setTimeout(resolve, milliseconds));

function eventFingerprint(event: CommunityInteractionEvent): string {
  return createHash('sha256')
    .update(
      JSON.stringify([
        event.eventId,
        event.schemaVersion,
        event.actorCommunityProfileId,
        event.targetOwnerRoutingReference,
        event.targetType,
        event.targetId,
        event.interactionKind,
        event.occurredAt,
        event.deepLink.kind,
        event.deepLink.postId,
      ]),
    )
    .digest('hex');
}

function projection(event: CommunityInteractionEvent): CommunityNotificationProjection {
  if (isReportNotice(event.interactionKind)) {
    return {
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_REPORT',
      ...REPORT_NOTICE_COPY[event.interactionKind],
      occurredAt: event.occurredAt,
      actionType: 'OPEN_COMMUNITY_GUIDELINES',
    };
  }
  if (event.interactionKind === 'POST_REMOVED') {
    return {
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_POST_REMOVED',
      title: 'Bài viết của bạn đã bị gỡ',
      body: 'Bài viết của bạn đã được gỡ khỏi Cộng đồng sau khi xem xét báo cáo vì chưa phù hợp với Quy tắc cộng đồng.',
      occurredAt: event.occurredAt,
      actionType: 'OPEN_COMMUNITY_GUIDELINES',
    };
  }
  if (event.interactionKind === 'COMMENT') {
    return {
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_COMMENT',
      title: 'Bài viết của bạn có phản hồi mới',
      body: 'Một thành viên đã bình luận về chia sẻ của bạn.',
      occurredAt: event.occurredAt,
      postId: event.deepLink.postId,
    };
  }
  if (event.interactionKind === 'REPLY') {
    return {
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_REPLY',
      title: 'Bình luận của bạn có phản hồi mới',
      body: 'Một thành viên đã tiếp tục cuộc trò chuyện hỗ trợ.',
      occurredAt: event.occurredAt,
      postId: event.deepLink.postId,
    };
  }
  return {
    eventId: event.eventId,
    ownerId: event.targetOwnerRoutingReference,
    kind: 'COMMUNITY_REACTION',
    groupingKey: 'POST:' + event.targetId,
    title: 'Bài viết của bạn nhận được sự đồng cảm',
    body: POST_REACTION_COPY[event.interactionKind],
    occurredAt: event.occurredAt,
    postId: event.deepLink.postId,
  };
}

@Injectable()
export class CommunityInteractionProjector {
  constructor(
    @Inject(CommunityNotificationJobs) private readonly repository: CommunityNotificationJobs,
  ) {}

  async project(event: CommunityInteractionEvent): Promise<void> {
    await this.repository.enqueue(projection(event), eventFingerprint(event));
  }
}

@Injectable()
export class KafkaCommunityInteractionDeadLetterPublisher
  implements CommunityInteractionDeadLetterPublisher, OnModuleInit, OnApplicationShutdown
{
  private producer?: Producer;

  constructor(
    @Inject(CONFIGURATION_TOKEN)
    private readonly configuration: ServiceConfiguration,
  ) {}

  async onModuleInit(): Promise<void> {
    if (
      !this.configuration.CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED &&
      !this.configuration.CONTENT_COMMUNITY_NOTICE_CONSUMER_ENABLED
    )
      return;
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
    this.producer = kafka.producer({ allowAutoTopicCreation: false, idempotent: true });
    await this.producer.connect();
  }

  async publish(deadLetter: CommunityInteractionDeadLetter): Promise<void> {
    if (!this.producer)
      throw new Error('Community interaction dead-letter producer is unavailable');
    await this.producer.send({
      topic: COMMUNITY_INTERACTION_DEAD_LETTER_TOPIC,
      acks: -1,
      messages: [{ key: deadLetter.sourceMessageDigest, value: JSON.stringify(deadLetter) }],
    });
  }

  async onApplicationShutdown(): Promise<void> {
    if (this.producer) await this.producer.disconnect();
  }
}

@Injectable()
export class CommunityInteractionConsumer implements OnModuleInit, OnApplicationShutdown {
  private readonly logger = new Logger(CommunityInteractionConsumer.name);
  private consumer?: Consumer;

  constructor(
    @Inject(CONFIGURATION_TOKEN)
    private readonly configuration: ServiceConfiguration,
    @Inject(CommunityInteractionProjector)
    private readonly projector: CommunityInteractionProjector,
    @Inject(COMMUNITY_INTERACTION_DEAD_LETTER_PUBLISHER_TOKEN)
    private readonly deadLetters: CommunityInteractionDeadLetterPublisher,
  ) {}

  async onModuleInit(): Promise<void> {
    if (!this.configuration.CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED) return;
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
    this.consumer = kafka.consumer({ groupId: COMMUNITY_INTERACTION_GROUP });
    this.consumer.on(this.consumer.events.CRASH, ({ payload }) => {
      this.logger.error(
        `Community interaction consumer crashed (${payload.error.name}), restart=${String(payload.restart)}`,
      );
    });
    await this.consumer.connect();
    await this.consumer.subscribe({ topic: COMMUNITY_INTERACTION_TOPIC, fromBeginning: true });
    void this.consumer
      .run({
        eachMessage: async ({ topic, partition, message }) => {
          await this.handle(topic, partition, message.offset, message.value);
        },
      })
      .catch(() => {
        this.logger.error('Community interaction consumer stopped unexpectedly');
      });
  }

  async handle(
    sourceTopic: string,
    partition: number,
    offset: string,
    value: Buffer | null,
  ): Promise<void> {
    let parsed: unknown;
    try {
      parsed = JSON.parse(value?.toString('utf8') ?? '');
    } catch {
      await this.park(sourceTopic, partition, offset, value, 'INVALID_JSON');
      return;
    }
    const event = CommunityInteractionEventSchema.safeParse(parsed);
    if (!event.success) {
      await this.park(sourceTopic, partition, offset, value, 'INVALID_EVENT');
      return;
    }

    for (let attempt = 1; attempt <= MAX_PROJECTION_ATTEMPTS; attempt += 1) {
      try {
        await this.projector.project(event.data);
        return;
      } catch (error) {
        if (error instanceof CommunityNoticeIdentityConflict) {
          await this.park(sourceTopic, partition, offset, value, 'INVALID_EVENT');
          return;
        }
        if (attempt === MAX_PROJECTION_ATTEMPTS) throw error;
        await wait(100 * 2 ** (attempt - 1));
      }
    }
  }

  async onApplicationShutdown(): Promise<void> {
    if (this.consumer) await this.consumer.disconnect();
  }

  private async park(
    sourceTopic: string,
    sourcePartition: number,
    sourceOffset: string,
    value: Buffer | null,
    errorCode: CommunityInteractionDeadLetter['errorCode'],
  ): Promise<void> {
    await this.deadLetters.publish({
      schemaVersion: '1.0',
      failedAt: new Date().toISOString(),
      sourceTopic,
      sourcePartition,
      sourceOffset,
      sourceMessageDigest: createHash('sha256')
        .update(value ?? Buffer.alloc(0))
        .digest('hex'),
      errorCode,
    });
  }
}
