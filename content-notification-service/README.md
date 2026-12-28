# Content and Notification Service

The service OpenAPI is v1.12.0. MB-677 adds the closed `OPEN_APPOINTMENT`
notification action used by Content-owned appointment push reminders.

## Appointment live inbox signals (MB-800, MB-891)

New eligible specialist appointment inbox inserts atomically enqueue migration
`31_add_specialist_notification_live_outbox.sql`'s dedicated outbox. Intake locks
the exact SPECIALIST preference row consistently with preference updates.
MB-891 adds USER rows for confirmation, rejection, decision expiry, and
specialist-actor cancellation, using the USER appointment preference and
`OPEN_APPOINTMENTS` action. The event does not carry a credit outcome, so copy
does not assert a refund. Migration `33_allow_user_appointment_live_outbox.sql`
allows new eligible USER rows in the same outbox.
Duplicates, fingerprint conflicts, rolled-back inserts and notification
`CANCELLED` rows create no creation event. Appointment status `CANCELLED` remains
an allowed notification and must not be confused with notification delivery state.
No legacy rows are backfilled or replayed; the 40 historical source payloads
without specialist recipient remain outside this feature.

`CONTENT_SPECIALIST_LIVE_RELAY_ENABLED=false` disables only the relay; eligible
new inbox inserts still enqueue. When enabled, typed configuration requires
`KAFKA_BOOTSTRAP_SERVERS`. No push-delivery flag changes. A one-second tick claims
at most 20 rows, one at a time, using expiring 30-second fencing tokens. Kafka I/O
runs after each short claim transaction. The relay rechecks owner/preferences,
kind/source, DELIVERED, deletion and expiry before publication, then sends the
strict minimized `content.notification.created` v1.0 fact to
`mentalbridge.content.notification-created.v1`, keyed by notification UUID.
An idempotent Kafka producer uses `acks=all`; only ACK permits a fenced
`PUBLISHED` outcome. Outages retry after 1/5/30/60 seconds up to five claims,
then remain observable `FAILED`; current suppression is terminal `SUPPRESSED`.
Safe event/correlation IDs, lag and outcome counts are logged without payloads.

`GET /internal/v1/notifications/{notificationId}/live-eligibility` reuses the
forwarded Identity bearer, requires exact USER or SPECIALIST role and derives owner only from
verified `sub`. It returns strict `{notificationId}` for current eligible rows,
uniform `404 NOTIFICATION_NOT_FOUND` for foreign/absent/suppressed rows, and 503
on storage uncertainty. Responses are `Cache-Control: private, no-store`.

Realtime owns the shared consumer, bounded retry/DLQ and ephemeral Redis fan-out.
It emits the separate named `notification.created` event on authenticated
`/realtime`; existing chat `realtime.event` v1 is unchanged. Kafka ACK and inbox
`DELIVERED` never mean socket receipt. Crash after ACK may repeat an event UUID;
disconnect/Redis loss may miss it. MB-801 (ngocquyen) must refetch inbox/list and
absolute unread count on connection.ready/reconnect and coalesce event-triggered
refetches. Read/delete/preference races resolve through current REST state. No
socket ACK, replay guarantee, reusable browser bearer or Community enablement is
introduced. Accepted transport authority remains ADR 0016; no new ADR is needed.

## Mobile reminder overview (MB-676)

`GET /api/v1/reminder-overview` is a USER-only, non-cacheable read in OpenAPI
v1.10.0 (payload v1.0). It composes current note-free Journal/Emotion facts,
persisted preferences and Content-owned delivery ledgers. Eligibility times are
bounded estimates; reads never run a producer or send a message. Settings stay
at the existing strong-ETag notification-preferences boundary.
See [scope, semantics and verification](../docs/mb-676-reminder-overview.md).

MB-691 implements the accepted [Community chat policy](../docs/policies/community-chat-policy-v1.md)
through recipient-specific `MESSAGE_RECEIVED`, `DIRECT_REQUESTED`, `GROUP_INVITED`
facts and separate comment-reaction facts. Content owns durable notice jobs and
inbox state; Community retains exact target/lifecycle authorization. Existing
MB-580/617 post/comment producers remain unchanged. No chat body, sender/group
name or health data enters Kafka, jobs, logs or provider payloads.

## Community notification delivery (MB-691)

`CONTENT_COMMUNITY_NOTICE_CONSUMER_ENABLED=true` requires Kafka and a dedicated
Content-owned PKCS#8 `CONTENT_COMMUNITY_NOTIFICATION_PRIVATE_KEY` plus
`CONTENT_COMMUNITY_NOTIFICATION_KEY_ID`. Community receives only its matching
X.509 public key and opt-in `COMMUNITY_CHAT_NOTIFICATION_ENABLED` flag. Set
`COMMUNITY_SERVICE_URL` to the Community owner. Ordinary Identity or Realtime
credentials cannot authorize this boundary. Both new flags default false.

The new consumer group `content-notification-community-notices-v1` reads the
existing chat topic and `mentalbridge.community.comment-reaction.v1`; provision
the latter using the versioned Compose Kafka initializer before rollout. It
ignores message-save/read-state/authorization transport facts, strictly checks
aggregate/target/key bindings, and parks poison diagnostics as digests in the
existing Community dead-letter topic. Transient intake storage/DLQ failures
retain the offset with 1–30-second backoff and heartbeats. Kafka is acknowledged
only after the minimized job or its terminal cancellation is committed.

Migration `26_add_community_notice_delivery.sql` adds jobs/receipts and nullable
inbox `grouping_key`. The existing interaction-v1 consumer also feeds this queue.
A bounded one-second worker tick claims at most 20 jobs, one at a time, under
30-second expiring fencing tokens. Claims survive process loss. Remote owner
reads finish before the local transaction; inbox insertion/grouping and terminal
job outcome commit together. Denied/expired/revoked targets cancel; owner
uncertainty retries without a cached grant. Quiet-hour work is scheduled for a
new check after 60 seconds, subject to bounded queue/HTTP delays; preference and
target authorization are checked again.
Opt-out at intake or delivery records a terminal outcome, preventing stale
replay after opt-in. Expired receipts are removed in bounded batches; old source
occurrences remain expired and cannot recreate a notice.

Supportive reactions join one active unread notice per recipient/target, with no
public actor list or inferred engagement count. Reading ends that group; another
new actor can start a new one. Duplicates never bump unread or resurrect a soft
deleted item. Chat source identity is kind + exact target per recipient, so a
new transport message ID does not repeat the logical notice. Existing v1 event
identities and historical inbox items remain compatible; no history backfill or
regrouping is performed.

New closed actions are `OPEN_COMMUNITY_CONVERSATION`, `OPEN_COMMUNITY_REQUEST`,
`OPEN_COMMUNITY_INVITATION` with their respective opaque target UUID. Their
canonical hrefs are `/community/chat/conversations/{id}`, `/community/chat/requests/{id}`,
`/community/chat/invitations/{id}`. These are backend consumer contracts: the
current frontend baseline does not implement these routes. Device-2 must map
the descriptors, implement those routes and reauthorize in Community before
enabling the end-user journey. A pending request/invitation never grants history.
This slice makes no browser/mobile `ui-ready` claim.

MB-675 supplies backend device registration and provider submission; mobile
permission prompts and safe-link handling remain MB-679 client work. Appointment
chat, message retraction and
per-user conversation deletion remain independent.

Roll out migrations, the authorization provider, then compatible consumers;
enable opt-in flags only after credentials/topics and frontend handoff are ready.
Rollback consumers before providers. Retain additive migrations and terminal
receipts; do not drop delivery state to roll back a binary.

NestJS service that owns reviewed self-help resource definitions, immutable exact-version Resource Eligibility v1 provenance, notification preferences, and durable notification delivery state. ADR 0009 removes the hotline catalogue from product scope. ADR 0012 keeps final SupportPlan admission in Care and clarifies that review/publication does not make a resource universally plan-eligible.

MB-617 adds an asynchronous consumer for the minimized
`mentalbridge.community.interaction.v1` fact. It creates generic comment,
reply, and first-reaction inbox entries without reading Community content or
introducing any synchronous Community-to-Notification dependency.

MB-565 wires bounded assessment, SupportGuide, and account facts into the same
durable USER notification center. Care emits authenticated result availability
and newly persisted guide availability through its transactional outbox;
Identity emits USER activation/restoration through its existing outbox topic.
Content strictly validates the versioned contracts, owns generic Vietnamese
copy and safe internal actions, applies `screeningReassessment` or
`resourceSystem` preferences, and persists either `DELIVERED` or `CANCELLED`.
Logical `<fact-type>:<aggregate-id>:<aggregate-version>` identities collapse
retries even when a transport envelope is replayed with a different message ID.
Malformed or conflicting Care facts are parked as digest-only metadata. Enable the Care path
with `CONTENT_CARE_USER_NOTIFICATION_CONSUMER_ENABLED=true`; Kafka remains
disabled by default for local development.

## Current capability

MB-564 materializes owner-visible Journal and emotion reminders plus factual
7/14/30-day streak milestones from a bounded periodic producer. Content pages
persisted channel/content-group preferences, applies quiet hours, and calls
Journal/AI's note-free projection with a dedicated service credential. Inbox
reads have no producer side effects. A failure for one owner is retried by a
later run without hiding persisted inbox history or stopping other owners.
Identity's transactional account lifecycle event initializes the default
preference aggregate for every newly registered `USER`. Duplicate delivery is
collapsed by the aggregate's unique owner key; specialist registrations do not
create user reminder preferences. The preference API retains `getOrCreate()` as
a compatibility repair path for accounts created before this consumer existed.

- `POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications` — ADMIN-only immutable eligibility publication with persisted idempotent replay
- `POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications/withdrawal` — ADMIN-only append-only eligibility withdrawal
- `POST /internal/v1/resource-eligibility:resolve` — authenticated USER-context batch resolution for Care with exact-version outcomes and no content or moderation payload
- `POST /internal/v1/resources/current-versions:resolve` — authenticated USER-context lookup of 1–50 unique resource IDs returning each current row version in request order (`null` only for a nonexistent ID); metadata only, never eligibility; DRAFT/ARCHIVED rows still report their version and database uncertainty is 503 with no partial result
- MB-337 controlled-demo eligibility matrix — six explicit immutable `vi-VN` resource-version decisions with reviewed provenance and Care-compatible fixture evidence
- `POST /api/v1/safety-directory:lookup` — public area or opt-in `nearLocation` lookup of CURRENT reviewed entries; location inputs are rounded to two decimals in memory and never logged/stored. Near results carry `distanceKm`, rank at most 20 coordinate-bearing facilities by haversine distance then UUID, and append CURRENT nationwide entries with null distance. Area results retain existing ordering and wording.
- `/api/v1/safety-directory/admin/entries` — ADMIN-only create, review/verify/activate, update/invalidate, deactivate, and audit-preserving lifecycle

- `GET /health/live` — liveness without a database dependency
- `GET /health/ready` — PostgreSQL readiness check
- `GET /api/v1/resources` — lists active reviewed published self-help resources; returns empty array when none match; returns neutral fallback when service is unreachable; no hotline number or emergency dispatch claim (ADR 0009)
- `GET /api/v1/resources/{id}` — without `contentVersion`, returns only the current active reviewed publication; an exact `contentVersion` may resolve its immutable publication snapshot after archive/correction without restoring catalogue visibility
- `GET /api/v1/resource-progress` and `PUT /api/v1/resource-progress/{resourceId}/{localDate}` — persist owner-scoped, non-clinical daily checklist/completion state without changing SupportPlan occurrences; a confirmed completion is terminal while checklist selections remain editable
- `GET|PUT|DELETE /api/v1/resource-bookmarks` — list, save the current exact reviewed version, or idempotently remove an authenticated owner's private bookmark
- `GET /api/v1/resource-bingo/{weekStart}` and `PUT /api/v1/resource-bingo/{weekStart}/items/{position}/self-confirmation` — read a retained Monday-based board and replace a reversible personal check under a strong ETag; exact-version Content verification remains a separate recomputed fact
- `GET /api/v1/notifications` — returns the authenticated owner's durable inbox newest first with bounded opaque cursor pagination and authoritative unread count
- `PATCH /api/v1/notifications/{id}/read`, `POST /api/v1/notifications/mark-all-read`, and `DELETE /api/v1/notifications/{id}` — persist idempotent read and tombstone lifecycle changes without exposing another owner's records
- MB-556 Review 1 catalogue — 15 Vietnamese resources with structured source metadata and verified YouTube actions for every `VIDEO`; legacy synthetic resources remain exact-ID compatible but are hidden from catalogue browsing
- `POST|DELETE /__test/content/outage` — test-only local outage switch; unavailable unless `E2E_TEST_MODE=true` and the exact `x-e2e-secret` is supplied
- Strict startup configuration, safe Problem Details, structured redacted request logs, CORS deny-by-default, and graceful NestJS shutdown
- `node-pg-migrate` baseline for the service-owned `mentalbridge_content_notification` database

Resource Eligibility v1 independently validates target domain, `PRIMARY`/`ADJUNCT` role, compatible instrument bands, support tier, locale and effective window. MB-589 completes the separate ADMIN editorial gate: only Identity ADMIN accounts listed in `RESOURCE_REVIEWER_ACCOUNT_IDS` may record an exact-version review decision; review state is server-owned and an approved, source-complete decision is required before publication. Publication stores an immutable snapshot, archive stores an append-only withdrawal, and a correction draft may start only after the current publication is archived. Correction drafts cannot be physically deleted because the stable resource root retains immutable publication history. Publishing never creates Resource Eligibility.

Admin resource create, draft update/delete, exact-version review, publish, archive, and correction-version operations are implemented in `../contracts/openapi/content-notification-service.yaml`. Safety screening and versioned safety guidance remain Care-owned behavior.

MB-562 also implements `GET|PATCH /api/v1/notification-preferences` for the
authenticated owner. The atomic preference aggregate covers `IN_APP`, `EMAIL`,
and `PUSH` channel choices, six independent content groups, timezone-aware quiet
hours, and email cadence/opt-ins. MB-675 adds authenticated owner-only Expo
device registration, encrypted token rotation/revocation, and privacy-minimized
native provider delivery. Expo ticket acceptance is recorded separately and is
never reported as end-device delivery.

MB-514 extends that same preference aggregate with the owner's local daily
digest and explicit resource-reminder times. The bounded wellbeing scheduler
builds only factual, approved resource and Journal activity projections,
respects email opt-in, cadence, timezone and quiet hours, and records a durable
per-owner/local-day delivery claim before calling Brevo. It never includes raw
Journal text, assessment answers, chat content, or automatic safety email.

Email delivery is disabled by default. To enable it, set
`WELLBEING_DIGEST_SCHEDULER_ENABLED=true` and provide
`IDENTITY_SERVICE_URL`, a shared 32-character-or-longer
`IDENTITY_NOTIFICATION_SERVICE_TOKEN`, plus `BREVO_API_KEY` and a verified
`BREVO_SENDER_EMAIL`. The same service token must be configured in Identity.
Keep the interval and database page size bounded with
`WELLBEING_DIGEST_SCHEDULER_INTERVAL_MS` and
`WELLBEING_DIGEST_BATCH_SIZE`. `BREVO_BASE_URL` and `BREVO_SENDER_NAME` are
optional operational overrides. `APPOINTMENT_REMINDER_HTTP_TIMEOUT_MS` also
bounds the Identity and Brevo calls of this delivery. Every attempt for one
delivery row sends that row's `id` as the Brevo idempotency key, so a retry after
an unknown outcome does not send a second email inside the provider's 15-minute
key lifetime.

Native push delivery is disabled by default. Registration requires
`CONTENT_PUSH_TOKEN_ENCRYPTION_KEY` (base64-encoded 32-byte key). Provider work
also requires `CONTENT_PUSH_DELIVERY_ENABLED=true`, `EXPO_ACCESS_TOKEN`, and the
same encryption key. `EXPO_PUSH_BASE_URL`, `CONTENT_PUSH_PROVIDER_TIMEOUT_MS`,
`CONTENT_PUSH_DELIVERY_INTERVAL_MS`, `CONTENT_PUSH_DELIVERY_BATCH_SIZE`, receipt
delays, and the per-owner device-command rate/window are bounded operational
overrides. Accepted Expo tickets are checked through delayed bounded receipts;
`DeviceNotRegistered` invalidates the registration, while a successful receipt
does not claim physical display. Disable the worker before rolling back; additive
registration and attempt evidence remains intact. CI uses a mocked provider and
does not constitute staging or real-device delivery evidence.

Administrator actions on resources and the safety directory are relayed from the
admin audit outbox whenever `KAFKA_BOOTSTRAP_SERVERS` is set.
`CONTENT_ADMIN_AUDIT_TOPIC` overrides the topic (default
`mentalbridge.admin.audit-event.v1`) and must match Identity's
`IDENTITY_AUDIT_INGESTION_TOPIC`.

MB-677 reuses Consultation's approved appointment status v2 event and current
notification-eligibility read to materialize one native appointment reminder
fact at the existing exact 60-minute target. The current preference, quiet
hours and exact appointment version are checked before materialization and
again before Expo submission. Quiet hours always win: work waits until quiet
hours end only when that instant is still before appointment start; otherwise
it is suppressed. Cancellation/reschedule invalidates the old fact and unsent
device attempts. Transient materialization failures retry within the same
three-attempt/start-time bound; an expired final processing lease is reconciled
to a timestamped terminal failure and cannot be sent later. The provider
payload remains generic and carries only the
notification UUID plus `OPEN_APPOINTMENT` and the opaque appointment UUID.
MB-855 adds one generic `SUPPORT_PLAN_DAILY_REMINDER` per owner and local day
at the owner's `dailyReminderTime` (default `20:00`). The reminder scheduler asks
Care's service-authenticated `POST /internal/v1/support-plan-reminder-eligibility`
(`CONTENT_CARE_BASE_URL`, `CONTENT_CARE_TIMEOUT_MS`,
`CONTENT_CARE_SUPPORT_PLAN_REMINDER_SERVICE_TOKEN`; blank disables it) for a
boolean only, and the push gate asks again before sending. No action title,
count or clinical detail reaches the inbox or push. See ADR 0044 amendment
MB-855.
MB-548 adds a separate, opt-in appointment email reminder. A minimized
Consultation status event materializes at most one row per
recipient/appointment/version, and rejection, expiry, cancellation, reschedule,
or ended states invalidate pending older versions. The scheduler rechecks
authoritative appointment truth, preference, timezone/quiet hours, and verified
delivery address immediately before Brevo delivery. It never sends at or after
the appointment start and never combines this message with the wellbeing digest.
`CONTENT_APPOINTMENT_CONSUMER_ENABLED=true` starts the appointment status
consumer. Invalid events, conflicting replays and a client account that owns a
specialist preference row are parked as digest-only metadata
(`contracts/events/content/appointment-status-dead-letter-v1.schema.json`) in
`CONTENT_APPOINTMENT_DEAD_LETTER_TOPIC` (default
`mentalbridge.content-notification.appointment-status-dead-letter.v1`), which
must exist before the consumer starts; storage failures keep the source offset.
Every Kafka consumer of this service logs a crash with the error name only.
Production enablement also requires Brevo per-contact tracking consent to be
enabled with unknown-contact tracking disabled; the adapter sends
`contactPixelTrackingConsent=false` for every reminder recipient.

MB-670 adds `PUT /api/v1/resource-bingo/{weekStart}/plan-sync` for the current
local week. Content forwards the owner's bearer and correlation ID to Care's
current RESOURCE-actions read, then retains at most nine plan tiles without
catalogue padding. Removed actions become retired items; a plan switch retains
a separate board. Journey reads return the latest board without changing it.
`GET /api/v1/resource-completion-evidence` returns the newest exact-version
completion or measured-practice fact for the owner's requested date, derived
from its server instant in the requested timezone. No fact returns 404;
provider/storage unavailability returns 503. Progress PUT accepts an optional
`resourceVersion` to pin a listed publication snapshot, with 409 for an
unavailable version. These Content facts do not directly mutate Care state.

Configure the Care query with `CONTENT_CARE_BASE_URL` (default
`http://localhost:8081`) and `CONTENT_CARE_TIMEOUT_MS` (default 5000 ms, allowed
100–5000 ms). The forwarded owner JWT authorizes the read; this query has no
service credential. Care errors leave the stored board unchanged.
The service `.env.example` sets the same 5000 ms timeout as the validated
maximum and the client fallback.

## Stack

- Node.js 22 or newer, strict TypeScript, NestJS 11
- PostgreSQL through `pg`
- `node-pg-migrate` for append-only PostgreSQL migrations
- Pino, Zod, Vitest, Supertest, and Testcontainers

## Local development

Copy `.env.example` to an untracked `.env`, provision the owned database, then run:

```bash
npm ci
npm run dev
```

The application loads `.env` only in development. Test and production environments require real process variables and never depend on a repository `.env` file.

When a local Docker Desktop container can reach the shared PostgreSQL port but
TLS 1.3 negotiation resets before authentication, set
`CONTENT_NODE_OPTIONS=--tls-max-v1.2` in the root Compose `.env` and recreate
only `content-notification`. Leave this option unset when TLS 1.3 works. The
remote database URL must still require TLS; this setting does not permit a
plaintext connection.

For live local E2E, set `E2E_TEST_MODE=true` and a random `E2E_TEST_SECRET` of at
least 16 characters. Any other mode value than `true` or `false` stops startup, and
an empty secret keeps the switch closed.
The Playwright harness can then toggle the service itself:

```powershell
$headers = @{ 'x-e2e-secret' = $env:E2E_TEST_SECRET }
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:3003/__test/content/outage -Headers $headers
Invoke-RestMethod -Method Delete -Uri http://127.0.0.1:3003/__test/content/outage -Headers $headers
```

This changes the Content provider state and lets the real BFF receive a genuine
dependency-unavailable response; it does not intercept or rewrite browser traffic.

### JWT authentication

This service verifies RS256 JWTs issued by Identity Service. For local development, each developer generates their own RSA key pair:

```powershell
# Windows
.\scripts\generate-local-jwt-keys.ps1
```

```bash
# Linux/macOS
./scripts/generate-local-jwt-keys.sh
```

Keys are written to `.local/secrets/` (git-ignored). Copy the generated public key value into `.env`:

```env
IDENTITY_JWT_ISSUER=https://identity.local.mentalbridge
IDENTITY_JWT_AUDIENCE=mentalbridge-api
IDENTITY_JWT_KEY_ID=local-development-key
IDENTITY_JWT_PUBLIC_KEY=-----BEGIN PUBLIC KEY-----\n...\n-----END PUBLIC KEY-----
IDENTITY_JWT_CLOCK_TOLERANCE_SECONDS=60
```

Identity Service must be configured with the corresponding private key (`IDENTITY_JWT_PRIVATE_KEY`).

## Migrations

Migration `27_plan_scoped_resource_bingo.sql` makes boards unique per owner,
local week and SupportPlan, persists latest-sync ordering, and adds nullable
action identity/version and retirement time to retained items. Existing boards
are preserved; their first plan-sync binds matching resources and retires
catalogue padding. Exact resource versions already exist on progress and
practice facts, so this migration does not rewrite those histories.

The application pool and `node-pg-migrate` share `DATABASE_URL`. Set `sslmode=require` or a stricter verified mode for remote PostgreSQL, then run:

```bash
npm run migration:check
npm run migrate:up
```

Migrations run explicitly before deployment and never on application startup. The database and login are operator prerequisites; migrations do not create databases or schemas. Once merged, an applied migration is never edited or rolled back in a shared environment; add a forward migration instead. Migration `2_remove_hotline_catalogue.sql` removes the obsolete table after the historical baseline is applied; migration `6_add_resource_eligibility_v1.sql` adds immutable publications, declarations, withdrawals and command replay snapshots without changing existing resource rows; migration `9_add_resource_source_provenance.sql` adds structured source fields, catalogue visibility, and VIDEO URL constraints.

Migration `10_persist_notification_preferences.sql` converts the legacy
channel/category matrix into one atomic owner aggregate while preserving any
existing owner choices.

Migration `11_persist_notification_inbox.sql` completes the durable inbox
aggregate with per-recipient source deduplication, occurred time, approved internal actions,
delivery state, optimistic lifecycle versioning, and a maximum 90-day retention
deadline. Inbox reads tombstone expired rows before returning active items.

Migration `12_add_journal_emotion_notification_kinds.sql` adds the four MB-564
Journal/emotion reminder and milestone kinds without rewriting historical
generic notifications. The scheduled producer uses `JOURNAL_AI_SERVICE_URL`,
the bounded `JOURNAL_AI_SERVICE_TIMEOUT_MS`, and the shared
`JOURNAL_AI_REMINDER_SERVICE_TOKEN`. Enable it with
`REMINDER_SCHEDULER_ENABLED=true`; interval and database page size are bounded
by `REMINDER_SCHEDULER_INTERVAL_MS` and `REMINDER_SCHEDULER_BATCH_SIZE`.
`CONTENT_ACCOUNT_LIFECYCLE_CONSUMER_ENABLED=true` consumes
`mentalbridge.identity.account-lifecycle.v1` from `KAFKA_BOOTSTRAP_SERVERS`.
Invalid JSON/schema facts and conflicting logical identities are parked as
digest-only metadata in
`mentalbridge.content-notification.account-preference-dead-letter.v1` before
their offsets advance. Valid account facts and preference initialization retry
storage up to three times locally (100ms/200ms delay). A continuing database
failure throws a sanitized retriable error and leaves the Kafka offset
uncommitted; KafkaJS uses exponential backoff (1s initial, 30s cap, five
attempts per cycle) and restarts the consumer. Recovery replays the original
record and commits only after the Content transaction succeeds. There is no
digest-only conversion of valid facts and no raw event body in diagnostics.

Migration `13_add_resource_daily_progress.sql` adds MB-603's owner-scoped daily
resource progress. It stores only resource/version references, a bounded action
identifier set, status, and timestamps; it never stores free-text reflection or
redefines SupportPlan occurrence tracking.

Migration `16_add_wellbeing_digest_delivery.sql` adds the MB-514 delivery-time
preferences and the durable wellbeing email delivery ledger. Its unique
owner/local-day/kind key prevents duplicate default digests, while bounded
claim, retry, provider outcome, and cancellation metadata make crashes,
provider outages, late runs, opt-out, and deleted recipients recoverable
without persisting message bodies or sensitive source content.
Migration `17_add_appointment_email_reminders.sql` adds the explicit appointment
email opt-in, version-deduplicated delivery state, and per-appointment consumer
checkpoint. The rows contain only safe scheduling/delivery metadata; recipient
email and rendered message bodies are not persisted.

Migration `18_add_community_interaction_notifications.sql` adds the Community
in-app content-group preference, three presentation kinds, and the approved
`OPEN_COMMUNITY_POST` action. Enable the consumer with
`CONTENT_COMMUNITY_INTERACTION_CONSUMER_ENABLED=true`. Strictly malformed or
incompatible facts are parked as digest/offset metadata in
`mentalbridge.content-notification.community-interaction-dead-letter.v1`; raw
event bodies are never copied to that topic or logs. Persistence failures remain
retryable and do not acknowledge the source offset.

Migration `19_complete_resource_editorial_lifecycle.sql` adds immutable exact-version
review decisions and publication snapshots plus append-only withdrawals. Existing
published and archived rows are backfilled without changing their content version.

Migration `20_add_resource_reward_visibility.sql` stores only the owner's optional
`VISIBLE` or `HIDDEN` reward presentation choice. MB-659 XP remains a deterministic,
bounded read model over exact reviewed completion and verified practice evidence;
source outages return 503 and are never represented as an authoritative zero.

Migration `21_persist_resource_engagement.sql` adds exact-version private
bookmarks plus versioned weekly Bingo self-confirmation. Verified Bingo evidence
is not copied into the board: reads reconcile current exact-version progress and
eligible plan-bound practice, so corrections cannot leave a fabricated mark.

Migration `22_add_private_achievement_preference.sql` stores only the owner's
versioned `VISIBLE` or `HIDDEN` gallery preference. `GET /api/v1/achievements`
calculates `achievement-rules-v1` from exact reviewed Resource facts and the
owner-bound minimized Journal/AI projection. Journal/AI failure is an explicit
per-domain unavailable state; it never becomes zero or stale progress.

Migration `36_add_achievement_and_moderation_notifications.sql` adds two
USER inbox kinds, both delivered live through the existing
`specialist_notification_live_outbox` → `mentalbridge.content.notification-created.v1`
→ realtime `notification.created` pointer:

- `ACHIEVEMENT_EARNED` (source `ACHIEVEMENT_V1`, identity = definition id,
  body = achievement title, targetless `OPEN_ACHIEVEMENTS` →
  `/achievements?highlight=<definitionId>`; the id rides only in the href because
  `action_target_id` is a UUID column).
  The reminder scheduler evaluates the garden catalog after its activity read, and
  `POST /api/v1/achievements/evaluations` runs the same evaluation on demand for the
  calling USER (same notification/in-app/quiet-hour gates; a call while one for the
  same owner is running returns `{ "notified": 0 }`). The
  `achievement_notice` ledger sends each definition once. The first
  evaluation per owner baselines already earned definitions without notifying.
  Gated by the milestone group and a `VISIBLE` gallery.
- `COMMUNITY_POST_REMOVED` from the Community `POST_REMOVED` interaction fact
  (fixed copy, no reason, reporter or moderator identity, targetless
  `OPEN_COMMUNITY_GUIDELINES` → `/terms`). Gated by the community-interaction group.
- `COMMUNITY_REPORT` (migration 37) from the Community `REPORT_RECEIVED`,
  `REPORT_ACTIONED` and `REPORT_DISMISSED` interaction facts, addressed to the
  reporter: fixed copy per kind, no reason text, author or moderator identity,
  targetless `OPEN_COMMUNITY_GUIDELINES`.
- Every other delivered USER Community notice (`COMMUNITY_COMMENT`, `_REPLY`,
  `_REACTION`, `_REQUEST`, `_INVITATION`) also enqueues a pointer, gated by the
  community-interaction group. `COMMUNITY_MESSAGE` does not: the chat workspace
  is already live, and a toast per message would be noise.
- `GROUP_INVITATION_ACCEPTED` chat facts become a `COMMUNITY_INVITATION` notice
  for the inviter (fixed copy without names, `OPEN_COMMUNITY_CONVERSATION` → the
  group), authorized by Community like the other chat notices.

The controlled Review 1 seed, MB-337 eligibility matrix, and visibly synthetic non-dialable safety-directory fixture are owner-module migrations with a separate ledger (`pgmigrations_review1`), so running normal schema migrations cannot accidentally mark controlled data as applied. The seeds reject drift from their reviewed decisions. Machine-readable resource inventory, reviewer rationale, explicit ineligible decisions, and Care requests are kept in `../contracts/fixtures/content/resource-eligibility-v1-controlled-demo.json`. No real safety contact is published by the controlled fixture. For the shared dev/staging database only, run:

```bash
npm run migrate:review1:up
```

Review 1 Compose runs schema migrations, controlled resources, the initial eligibility publication, and the MB-556 reviewed catalogue sequentially through `npm run migrate:review1-demo`. The MB-556 copy is an implementation draft and still requires the documented clinical, legal, and licensing review before production publication. Future production deployment must run `npm run migrate:up` only.

## Verification

```bash
npm run quality
```

From the repository root, the same required gate is
`npm --prefix content-notification-service run quality`.

The required module quality command runs formatting, lint, type checking, unit/HTTP tests,
contract and migration checks, the PostgreSQL integration suite, and the production build.
The integration suite requires Docker for its disposable PostgreSQL container. Individual
commands remain available for focused development:

```bash
npm run format:check
npm run lint
npm run typecheck
npm test
npm run test:integration
npm run contract:check
npm run migration:check
npm run build
```

## Production image

```bash
docker build -t content-notification-service .
docker run --env-file .env -p 3003:3003 content-notification-service
```

Production credentials must be injected by the deployment environment; do not use a committed `.env` file.

## Achievement garden (2026-12-05)

The private garden adds factual distinct-day milestones at 3/7/14 days and Resource variety 5/7 and practice 14-day definitions. Journal/AI provides minimal aggregate source instants only with internal `garden=true`; legacy callers retain their response shape. Content keeps old rules and fails only new rules closed when evidence is absent. The public garden=true opt-in exposes 21 items including Companion and the still-deferred Journey; default and preference responses preserve the deployed 11-item/four-source mobile contract. No migration or source-content transfer is required. See `docs/policies/private-achievement-policy-v1.md` for the approved amendment.

## bugs-r1 resource journey cycle day (2026-12-07)

Resource journey input accepts optional supportPlan.currentDay (integer 1–14)
forwarded from Care PlanResourceActionsV1. The planner uses it for day/stage,
including paused days and day-14 review, falling back to activatedAt only when
absent. The Care resource-actions client validates and retains the optional field.
Frontend regenerates content-notification-service.yaml and forwards the Care day
for the current journey. Existing journey assignment identity and immutable
resource selection remain unchanged; no event or database migration is needed.
