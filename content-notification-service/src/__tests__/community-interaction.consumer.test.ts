import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { describe, expect, it, vi } from 'vitest';

import {
  CommunityInteractionConsumer,
  CommunityInteractionProjector,
} from '../community-notifications/community-interaction.consumer.js';
import type { CommunityNotificationJobs } from '../community-notifications/community-notification.jobs.js';
import {
  COMMUNITY_INTERACTION_TOPIC,
  CommunityInteractionEventSchema,
  type CommunityInteractionDeadLetter,
  type CommunityInteractionDeadLetterPublisher,
  type CommunityInteractionEvent,
  type CommunityNotificationProjection,
} from '../community-notifications/community-interaction.types.js';

const event: CommunityInteractionEvent = {
  eventId: '10000000-0000-4000-8000-000000000001',
  schemaVersion: '1.0',
  actorCommunityProfileId: '10000000-0000-4000-8000-000000000002',
  targetOwnerRoutingReference: '10000000-0000-4000-8000-000000000003',
  targetType: 'POST',
  targetId: '10000000-0000-4000-8000-000000000004',
  interactionKind: 'COMMENT',
  occurredAt: '2026-10-05T08:00:00.000Z',
  deepLink: {
    kind: 'COMMUNITY_POST',
    postId: '10000000-0000-4000-8000-000000000004',
  },
};

describe('Community interaction notification consumer', () => {
  it('keeps its strict runtime schema aligned with the frozen Community v1 contract', async () => {
    const contract = JSON.parse(
      await readFile(
        fileURLToPath(
          new URL(
            '../../../contracts/events/community/community-interaction-v1.schema.json',
            import.meta.url,
          ),
        ),
        'utf8',
      ),
    ) as {
      required: string[];
      properties: Record<string, { enum?: string[]; const?: string }>;
    };

    expect(contract.required).toEqual(
      Object.keys(event).filter((key) => key !== 'actorCommunityProfileId'),
    );
    expect(contract.properties.schemaVersion.const).toBe('1.0');
    expect(contract.properties.interactionKind.enum).toEqual([
      'COMMENT',
      'REPLY',
      'SUPPORT',
      'RELATE',
      'THANK_YOU',
      'LIKE',
      'EMPATHY',
      'CHEER',
      'GROWTH',
      'POST_REMOVED',
      'REPORT_RECEIVED',
      'REPORT_ACTIONED',
      'REPORT_DISMISSED',
    ]);
    expect(CommunityInteractionEventSchema.parse(event)).toEqual(event);
    expect(() =>
      CommunityInteractionEventSchema.parse({ ...event, content: 'private body' }),
    ).toThrow();
  });

  it.each([
    ['SUPPORT', 'Một thành viên đã gửi sự ủng hộ tới chia sẻ của bạn.'],
    ['RELATE', 'Một thành viên cảm thấy đồng điệu với chia sẻ của bạn.'],
    ['THANK_YOU', 'Một thành viên đã gửi lời cảm ơn tới chia sẻ của bạn.'],
    ['LIKE', 'Một thành viên đã thích chia sẻ của bạn.'],
    ['EMPATHY', 'Một thành viên đã bày tỏ sự đồng cảm với chia sẻ của bạn.'],
    ['CHEER', 'Một thành viên đã gửi lời động viên tới chia sẻ của bạn.'],
    ['GROWTH', 'Một thành viên đã chọn “Đang lớn lên” cho chia sẻ của bạn.'],
  ] as const)('projects %s with its supportive copy', async (interactionKind, body) => {
    const enqueue = vi.fn().mockResolvedValue(undefined);
    const projector = new CommunityInteractionProjector({
      enqueue,
    } as unknown as CommunityNotificationJobs);
    await projector.project({ ...event, interactionKind });
    expect(enqueue.mock.calls[0]?.[0]).toMatchObject({ kind: 'COMMUNITY_REACTION', body });
  });

  it('projects generic copy and only approved routing metadata', async () => {
    const materialize = vi.fn().mockResolvedValue({
      notificationId: '20000000-0000-4000-8000-000000000001',
      delivered: true,
      replayed: false,
    });
    const projector = new CommunityInteractionProjector({
      enqueue: materialize,
    } as unknown as CommunityNotificationJobs);

    await projector.project(event);

    const [projected, fingerprint] = materialize.mock.calls[0] as [
      CommunityNotificationProjection,
      string,
    ];
    expect(Object.keys(projected)).toEqual([
      'eventId',
      'ownerId',
      'kind',
      'title',
      'body',
      'occurredAt',
      'postId',
    ]);
    expect(projected).toMatchObject({
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_COMMENT',
      postId: event.deepLink.postId,
    });
    expect(JSON.stringify(projected)).not.toMatch(
      /actorCommunityProfileId|targetId|email|journal|assessment|supportPlan|media|private/i,
    );
    expect(fingerprint).toMatch(/^[0-9a-f]{64}$/);
  });

  it('projects a moderation removal to its author without actor or post link', async () => {
    const { actorCommunityProfileId: _actor, ...removal } = {
      ...event,
      interactionKind: 'POST_REMOVED' as const,
    };
    const enqueue = vi.fn().mockResolvedValue(undefined);
    const projector = new CommunityInteractionProjector({
      enqueue,
    } as unknown as CommunityNotificationJobs);

    await projector.project(CommunityInteractionEventSchema.parse(removal));

    expect(enqueue.mock.calls[0]?.[0]).toEqual({
      eventId: event.eventId,
      ownerId: event.targetOwnerRoutingReference,
      kind: 'COMMUNITY_POST_REMOVED',
      title: 'Bài viết của bạn đã bị gỡ',
      body: 'Bài viết của bạn đã được gỡ khỏi Cộng đồng sau khi xem xét báo cáo vì chưa phù hợp với Quy tắc cộng đồng.',
      occurredAt: event.occurredAt,
      actionType: 'OPEN_COMMUNITY_GUIDELINES',
    });
    expect(
      CommunityInteractionEventSchema.safeParse({
        ...removal,
        actorCommunityProfileId: event.actorCommunityProfileId,
      }).success,
    ).toBe(false);
    expect(
      CommunityInteractionEventSchema.safeParse({ ...removal, targetType: 'COMMENT' }).success,
    ).toBe(false);
    expect(
      CommunityInteractionEventSchema.safeParse({ ...event, actorCommunityProfileId: undefined })
        .success,
    ).toBe(false);
  });

  it.each([
    ['REPORT_RECEIVED', 'Đã nhận báo cáo của bạn'],
    ['REPORT_ACTIONED', 'Báo cáo của bạn đã được xử lý'],
    ['REPORT_DISMISSED', 'Báo cáo của bạn đã được xem xét'],
  ] as const)(
    'projects %s to the reporter without actor, post link or reason',
    async (interactionKind, title) => {
      const { actorCommunityProfileId: _actor, ...notice } = {
        ...event,
        targetType: 'COMMENT' as const,
        targetId: '10000000-0000-4000-8000-000000000005',
        interactionKind,
      };
      const enqueue = vi.fn().mockResolvedValue(undefined);
      const projector = new CommunityInteractionProjector({
        enqueue,
      } as unknown as CommunityNotificationJobs);

      await projector.project(CommunityInteractionEventSchema.parse(notice));

      const projected = enqueue.mock.calls[0]?.[0] as CommunityNotificationProjection;
      expect(projected).toMatchObject({
        eventId: event.eventId,
        ownerId: event.targetOwnerRoutingReference,
        kind: 'COMMUNITY_REPORT',
        title,
        actionType: 'OPEN_COMMUNITY_GUIDELINES',
      });
      expect(projected.postId).toBeUndefined();
      expect(projected.actionTargetId).toBeUndefined();
      expect(
        CommunityInteractionEventSchema.safeParse({
          ...notice,
          actorCommunityProfileId: event.actorCommunityProfileId,
        }).success,
      ).toBe(false);
      expect(
        CommunityInteractionEventSchema.safeParse({
          ...notice,
          targetType: 'POST',
        }).success,
      ).toBe(false);
    },
  );

  it('parks malformed and incompatible messages without copying raw payloads', async () => {
    const parked: CommunityInteractionDeadLetter[] = [];
    const deadLetters: CommunityInteractionDeadLetterPublisher = {
      publish: async (item) => {
        parked.push(item);
      },
    };
    const projector = { project: vi.fn() } as unknown as CommunityInteractionProjector;
    const consumer = new CommunityInteractionConsumer(
      { CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED: false } as never,
      projector,
      deadLetters,
    );

    await consumer.handle(COMMUNITY_INTERACTION_TOPIC, 2, '10', Buffer.from('{raw-private-body'));
    await consumer.handle(
      COMMUNITY_INTERACTION_TOPIC,
      2,
      '11',
      Buffer.from(JSON.stringify({ ...event, schemaVersion: '2.0' })),
    );

    expect(parked.map((item) => item.errorCode)).toEqual(['INVALID_JSON', 'INVALID_EVENT']);
    expect(parked[0]).toEqual(
      expect.objectContaining({
        sourceTopic: COMMUNITY_INTERACTION_TOPIC,
        sourcePartition: 2,
        sourceOffset: '10',
        sourceMessageDigest: expect.stringMatching(/^[0-9a-f]{64}$/),
      }),
    );
    expect(JSON.stringify(parked)).not.toContain('raw-private-body');
    expect(projector.project).not.toHaveBeenCalled();
  });

  it('retries a transient projection failure and then lets the Kafka offset complete', async () => {
    const project = vi
      .fn()
      .mockRejectedValueOnce(new Error('database unavailable'))
      .mockResolvedValue(undefined);
    const consumer = new CommunityInteractionConsumer(
      { CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED: false } as never,
      { project } as unknown as CommunityInteractionProjector,
      { publish: vi.fn() },
    );

    await consumer.handle(COMMUNITY_INTERACTION_TOPIC, 0, '12', Buffer.from(JSON.stringify(event)));

    expect(project).toHaveBeenCalledTimes(2);
  });
});
