# Realtime Service specification

Current durable message ownership below describes appointment chat. The
[Community chat proposal / MB-COMMUNITY-CHAT-001](../adr/0042-community-chat-contract.md)
keeps peer messages in Community-owned PostgreSQL and limits Realtime to
authorized transport and ephemeral presence. It is not implemented by MB-684
and cannot reuse appointment tickets, rooms, eligibility or message storage.

## Business boundary

Realtime owns conversations, encrypted messages, attachments metadata, tombstones, receipts, client WebSocket sessions, presence, and owner-specific message moderation. MongoDB is durable truth; Redis holds only expiring presence/routing/fan-out/rate/idempotency state. Consultation/Care remain authorization authorities.

## Use cases and acceptance

| Capability               | Main behavior                                                                                              | Acceptance                                                                                                                                                                         |
| ------------------------ | ---------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Conversation eligibility | Create/open exactly one conversation for an eligible confirmed `IN_APP_CHAT` appointment                   | No unrestricted specialist direct message; every open/subscribe/send reauthorizes appointment status and `[scheduledStartAt, scheduledEndAt)`; dependency uncertainty fails closed |
| Messaging                | Persist message then acknowledge/fan out with client idempotency                                           | Same sender/clientMessageId returns original; server assigns sender/context; Redis/Kafka failure cannot lose durable message                                                       |
| History/reconnect        | Cursor list and resynchronize missed state                                                                 | Stable ordering/tie-breaker; reconnect recovers through REST; back-pressure and size limits explicit                                                                               |
| Receipts/presence        | Maintain high-water delivered/read marks and TTL presence                                                  | Stale receipt cannot move backward; presence may become unknown on Redis failure; no durable content in Redis                                                                      |
| Completion evidence      | Forward explicit check-in, bounded server-observed presence, and accepted-message metadata to Consultation | Subscribe alone never counts; no raw message content crosses; evidence failure is retryable and cannot fabricate completion                                                        |
| Tombstone/moderation     | Delete display content and process scoped report/action                                                    | Retention policy decides ciphertext removal; report grants no broad conversation access; evidence/action audited                                                                   |
| Live notification        | Consume safe `NotificationCreated` and emit to existing session                                            | Durable notification remains owned elsewhere; duplicate event does not duplicate side effect beyond defined delivery semantics                                                     |

## Implementation design

- Feature slices: `conversations`, `messages`, `history`, `receipts`, `presence`, `websocket`, `notification-delivery`, `message-moderation`.
- Runtime: Node.js 22 or newer, strict TypeScript, NestJS 11, Socket.IO 4 through NestJS gateways, official MongoDB and Redis clients, `migrate-mongo`, KafkaJS, Pino, OpenTelemetry, Vitest, and Testcontainers as defined in `docs/nodejs-service-stack.md`.
- OpenAPI owns history/recovery; versioned WebSocket schemas own commands/acks/errors; Kafka schemas own minimized integration facts.
- Conversation history may remain read-only after a slot under retention policy, but join/send never becomes 24/7 specialist messaging. Subscription cancellation closes future conversations immediately; an already-started confirmed session remains writable only until its scheduled end.
- ADR 0017 approves `IN_APP_VIDEO` as the second v2 mode, but Realtime does not
  implement signaling, rooms, credentials, presence evidence, recording
  prohibition, channel shutdown, or failure behavior until the detailed
  versioned contract assigns them. External meeting links are not a fallback.
- Mongo migrations enforce validators/indexes. Persist before ack, then Redis fan-out and recoverable Kafka publication. Attachments use private object storage, not Mongo blobs.
- Define heartbeat, reconnect, ordering, payload/back-pressure/rate limits and cross-instance failure semantics before gateway implementation.

## Ordered tasks

- [x] RT-01 Scaffold the NestJS/TypeScript service with bounded feature packages, Socket.IO gateway, typed configuration, health/readiness, lint, test, and build commands.
- [ ] RT-02 Resolve appointment join grace, read-only history, attachment, tombstone/retention and moderation policies; define video separately before enabling that channel.
- [ ] RT-03 Define conversation/history OpenAPI, WebSocket schemas and Kafka event contracts.
- [x] RT-04 Add migrate-mongo validators/indexes and encrypted-content/data documentation.
- [x] RT-05 Implement owner-authorized appointment conversation lifecycle and REST history.
- [~] RT-06 Implement one-use credential authenticated WebSocket subscribe/send and idempotent persist-before-ack; cross-instance Redis fan-out remains.
- [~] RT-07 Implement presence and client reconnect/resync; receipts and live notification delivery remain.
- [x] RT-08 Implement appointment-message tombstones, scoped reporting, ADMIN review, and durable audit evidence (MB-694).
- [ ] RT-09 Verify unauthorized subscription, duplicate send, ordering, reconnect, Redis loss, Kafka retry, dependency timeout and rate/back-pressure limits.
- [ ] RT-10 Add observability/configuration, README, and pass Node/contract/Mongo/Redis/Kafka gates.

## Sprint 1 boundary

Sprint 1 covers RT-01, the foundational contract and migration parts of RT-03/RT-04, authenticated socket connection, TTL presence, and durable MongoDB message/history primitives. Appointment eligibility integration, user-visible production chat, Redis cross-instance fan-out, Kafka publication, receipts, moderation, and live notification delivery remain deferred until their owner contracts exist.

The current foundation publishes Realtime REST and WebSocket v1 contracts, validates Identity-issued RS256 access tokens through the connected session's expiry boundary, maintains bounded TTL presence, and encrypts and idempotently persists messages before acknowledgement. Duplicate retries of a visible message emit its live event again for receivers to deduplicate by message ID, and acknowledgements report live delivery as not applicable until fan-out or receipts can prove it.

MB-382 implements cursor history and the production Consultation eligibility adapter. Subscribe, send and history are reauthorized against the participant-bound appointment and server clock; dependency uncertainty fails closed. A one-use Redis ticket keeps the reusable Identity bearer out of browser JavaScript. Encryption rotation retains prior key versions in a configured decryption keyring so stored messages remain readable during a controlled rotation.

MB-383 adds the explicit `conversation.check-in` command. Only checked-in
appointment conversations accumulate presence from successful server heartbeat
processing. Reconnect subscription can resume future presence after Consultation
confirms the prior explicit check-in, but that subscription itself remains
non-evidence. Accepted messages send only their IDs/timestamps to Consultation.
