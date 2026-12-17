# PostgreSQL Data Model

Start with the [canonical domain model](../domain-model/README.md) and its
[PostgreSQL logical models by service](../domain-model/relational/README.md)
for entities, ownership, and diagrams. That SQL is read-only documentation and
must never be executed. Each module owns a separate PostgreSQL database and its
default `public` schema; the service's migration history is the only executable
runtime source of truth. Exact field purposes are documented in the
[PostgreSQL field data dictionary by service](postgresql-field-data-dictionary.md).

## Ownership

MB-670 Care migration `031` permits bounded Content practice/completion evidence
for native RESOURCE occurrences. The one-fact-one-occurrence unique index is
owner-scoped because a daily completion ID is resource/date within its owner.
Content migration `27_plan_scoped_resource_bingo.sql` makes boards unique per owner/week/plan and adds nullable
external action references plus retirement; existing exact fact-version columns
are reused. `last_synced_at` selects a week's latest synced board independently
of its concurrency version. No migration rewrites legacy v2 occurrences or
deletes historical board checks. See [ADR 0043](../adr/0043-plan-scoped-resource-progress.md).

MB-669 adds nullable cycle state only for `support-plan-proposal-v1` native plans,
under `030-support-plan-proposal-cycle.sql` (`care-031`). The stored IANA timezone,
cycle number, local start date and pause intervals derive a 14-day review date;
passing that date performs no lifecycle write. Explicit review-due continuation
uses the existing owner-scoped idempotent command table and creates a new ONCE
reassessment schedule/occurrence. Resume ends the previous review schedule and
cancels only its open/pause-cancelled occurrence before creating the shifted one;
completed and skipped evidence stays unchanged. Existing-policy and v2 rows are
not backfilled.

| Service database | Owner | Main aggregates |
| --- | --- | --- |
| `mentalbridge_identity` | Identity Service | account, role, refresh session, verification/reset token |
| `mentalbridge_care` | Care Service | user profile, consent, anonymous session, questionnaire, assessment result, safety, SupportEvaluation, Support Guide, SupportPlan lifecycle/activity occurrences |
| `mentalbridge_consultation` | Consultation Service | specialist approval, current service entitlement, online availability, appointments, service-credit periods/ledger, and appointment status outbox |
| `mentalbridge_community` | Community Service | posts/comments/supportive reactions, blocks/moderation, private peer messages, requests/invitations/membership and owner outboxes |
| `mentalbridge_content_notification` | Content/Notification Service | reviewed resource definitions, exact-version eligibility provenance, notification preferences/inbox, Community notice jobs/receipts, and appointment email reminder delivery state |
| owner-local tables | each producer; Governance reads safe events | implemented owner outbox/audit tables only; deletion/retention projections remain proposed |

ADR 0005 assigns billing to Consultation; ADR 0017 amends the v2 catalogue to
`FREE`/`PLUS`/`PREMIUM` and real money to VND/MoMo only. MB-377 implements the
credit period, indivisible credit, and append-only transition ledger derived
from the current entitlement read model. Payment and subscription tables remain
`PROPOSED`. Exact VND prices, fixed
per-credit `creditAllocation`, provider credentials/contracts, settlement,
chargeback reconciliation, and retention must be finalized before real money
is enabled; runtime FX is prohibited.

Cross-owner identifiers in the canonical logical model make relationships visible but are not physical foreign keys. Executable service migrations store immutable external UUIDs and validate through APIs/events. Do not emulate distributed joins on request paths.

MB-691 adds Community migration `0021-community-comment-reactions.yaml` and
Content migration `26_add_community_notice_delivery.sql`. Community keeps one
supportive reaction per comment/actor; Content stores minimized durable notice
jobs, terminal receipts and nullable inbox grouping metadata. Exact chat target
authorization is an owner REST read before the local Content transaction.
See [MB-691 evidence](../story-mb-691-community-notification-evidence.md).

## Shared column policy

- UUID primary keys are generated server-side using `gen_random_uuid()`.
- `created_at`/`updated_at` are UTC `timestamptz`; application code must update `updated_at`.
- `version` supports optimistic locking on concurrently edited aggregates.
- Status fields use `varchar` plus `CHECK`, allowing controlled migrations without PostgreSQL enum coupling.
- Email uses `citext` for case-insensitive uniqueness.
- Sensitive free text is absent unless the owner use case requires it. Journal and appointment chat bodies live in MongoDB; Community peer chat uses owner-encrypted PostgreSQL content; documents live in private object storage.
- Foreign keys use restrictive deletion by default. User deletion is orchestrated explicitly rather than cascaded accidentally.

## Key integrity decisions

### Identity

- `account.email` is unique and normalized by `citext`.
- Refresh tokens and one-time tokens store hashes only.
- Each account stores exactly one immutable `role_code`. Public accounts are `USER` or `SPECIALIST`; a partial unique index permits at most one dedicated `ADMIN` account, seeded in capstone dev/staging under the [ADR 0008 amendment](../adr/0008-single-role-accounts-and-admin-bootstrap.md#amendment-2026-11-04-capstone-devstaging-admin-seed) and operator-provisioned in production. Runtime role promotion and replacement are not supported.

### Consent

- `consent_decision` records the legal/policy text version and evidence of each platform-level decision.
- `specialist_access_grant` is an explicit user-to-specialist grant with purpose and expiry.
- `specialist_access_scope` stores allowed scopes; selected journal IDs belong in `specialist_journal_access` because journal documents are external.
- Revocation timestamps preserve history while current authorization checks require `revoked_at IS NULL` and non-expired grants.

### Assessment, safety, and support

- The MB-88 executable Care migration separates questionnaire definitions, questions, score bands, submissions, answers, and results so client answers cannot become authoritative scoring fields.
- Definitions/questions are versioned; one published definition per instrument/locale is selected as current, and each version retains its source reference and scoring identity.
- Submission ownership is exclusive: one authenticated Care profile or one isolated anonymous session, never both. Anonymous sessions store a token hash and expiry; only an explicit user-initiated claim records the claiming account and episode (submissions stay anonymous, the claim copies them). Anonymous submissions carry a required retention deadline.
- Submission answers are constrained to 0..3, unique per question, and use composite foreign keys so every answer belongs to the submission's exact questionnaire definition.
- Stored total score and screening band live in the one-to-one result and are authoritative only after server validation; `scoring_version` records the algorithm, `safety_item_positive` preserves the questionnaire fact, and the paired safety status/policy version records the independent response decision.
- Support-tier results store policy version, reason codes and exact source IDs to make decisions reproducible; safety status remains a separate assessment result.
- Existing `mb-support-routing-capstone-v1` rows remain immutable coarse evaluations. They preserve PHQ-9 and GAD-7 evidence separately and are not a global severity or sufficient plan-eligibility decision.
- Resource Eligibility v1 is Content-owned, append-only and exact-versioned under #50. Domain-aware SupportEvaluation v2 is additive Care-owned persistence under #48. MB-372 adds deterministic SupportPlan draft persistence/reload; MB-373 adds admitted-choice replacement with optimistic concurrency, audited idempotent activation, exact revalidation, and one-current-plan enforcement. MB-513 adds deterministic local-time schedules, persisted occurrences, and their effects from plan lifecycle transitions. MB-374 owns the explicit pause/resume/complete/discard journey, an optional constrained completion-reason code, and a partial owner/time index for immutable terminal-plan history; it does not store free-text completion notes. MB-376 adds constrained mutable engagement fields to exact occurrences and a minimized atomic outbox fact; private reflection stays out of that event. MB-560 adds Consultation proposal rationale provenance plus the Care-owned `plan_change_request` review/decision snapshot and accepted replacement audit link. None of these migrations rewrites historical v1 evaluation or reviewed-resource rows.

### Booking model status

- Availability, appointment requests, specialist decisions, and deterministic expiry are `ACTIVE`; later session evidence entities in this section remain approved `PROPOSED` models until an owner migration exists.
- Availability uses `[start_at, end_at)` semantics and validates start before end.
- An approved specialist publishes discrete 60-minute online slots as UTC instants plus an IANA display timezone. MB-362 stores no PracticeLocation, phone, or external meeting link. A later booking flow snapshots start, end, timezone, and modality without mutating the source slot.
- An exclusion constraint prevents overlapping active slots for the same specialist.
- A partial unique index permits only one active appointment per slot.
- A second partial unique index permits only one active appointment per credit; booking locks the slot and credit together.
- `appointment_status_history` records MB-360 suspension cancellations and MB-379 idempotent acceptance, rejection, and expiry outcomes while accepting shared lifecycle states including MB-558 `IN_PROGRESS`.
- MB-384 `appointment_video_room` owns opaque LiveKit room/participant mapping and durable closure retries. Migration 023 adds video-only SESSION_ENDED provenance with credit HELD; it does not enable video financial settlement or weaken historical chat completion constraints.
- Migration 024 adds minimized `appointment_video_event` join/leave/room-finish metadata. Provider signatures are verified before owner persistence; duplicate/reordered events never mutate financial state. The hourly bounded 90-day cleanup preserves disputes/valid holds and historical business facts, removes attendance rows, and anonymizes provider mapping identifiers into a PURGED tombstone.
- Migration 025 adds the immutable Specialist video-confirmation audit and composite owner link. Only confirmed, closed, paired-evidence verification can use the existing completion fact/CONSUMED ledger/MB-516 earning transaction. Pending retries have a room-owned fairness cursor; unresolved verification after 24 hours stays HELD and is marked for manual review, never automatically released or settled.
- `appointment_outbox_event` atomically records minimized versioned status facts used by the independent appointment-reminder consumer; raw health, Journal, assessment, brief, and chat content are excluded.
- Content/Notification owns one `appointment_email_reminder` per recipient/appointment/version and one latest-version checkpoint. It persists status and provider evidence, but not the delivery email address or rendered email body.
- Historical v1 may retain `IN_PERSON` appointment provenance. New MB-362 slots
  accept only `IN_APP_CHAT` and capability-gated `IN_APP_VIDEO`; video session
  runtime remains unavailable until its detailed provider contract passes.
- At `scheduled_end_at`, v2 records `SESSION_ENDED` and closes the channel.
  Separate accepted server/provider evidence is required for `COMPLETED`.
- Appointment persistence must retain evidence, dispute,
  `SessionSummary`/`AgreedNextSteps`, reuse approval, and PlanChangeRequest
  provenance without rewriting historical snapshots.

### Subscription, earning, and settlement

- Published plan versions are immutable and store price, non-consultation allocation, per-credit allocation, credit count, and specialist share in integer minor units/basis points.
- A verified, deduplicated payment webhook activates a period and grants one credit row per entitlement exactly once.
- MoMo is the only production payment provider. Payment rows retain `orderId`, `requestId`, positive `transId`, `resultCode`, `payType`, and exact/parsed `responseTime` separately; `FAKE` is local/CI only and exercises the same shape.
- `momo_payment_ipn` snapshots the full required non-sensitive contract, contract/key versions and hashes of the payload plus sensitive/free-text signed fields. Its deterministic SHA-256 tuple key provides replay protection.
- `safe_optional_details` stores only versioned allow-listed non-sensitive optional MoMo fields. Raw IPN/signature, decoded `orderInfo`/`extraData`, and wallet identifiers are never persisted.
- Available credit count is derived from authoritative credit rows. The append-only ledger records reservations, releases, upgrade holds, consumption, expiry, forfeiture, and revocation.
- `PLUS`-to-`PREMIUM` upgrade records actual total/remaining period seconds,
  rounded-down feature residual, held-credit value, offset, and amount due in
  VND. Held credits prevent booking/upgrade double use.
- Downgrade and user-initiated refund are not represented. Provider chargeback remains an external reconciled payment outcome.
- Cancellation disables paid features immediately, cancels future appointments, and revokes their credits. A confirmed appointment already inside its scheduled window is the sole exception and may finish at its snapshotted end instant.
- Evidence-backed appointment completion consumes one credit and creates one
  earning snapshot equal to 70% of its fixed `creditAllocation`.
  `SESSION_ENDED`, cancellation, no-show, and dispute create no earning.
- The earning and payout tables are active under ADR 0032: a seven-day hold,
  100,000 VND minimum withdrawal, at most one on-demand payout per specialist
  per server day, and a deterministic fake provider for local/CI.
- ADR 0047's MB-787 amendment permits separately configured PAYOS bank payouts
  on staging after manual confirmation of each destination revision; MoMo
  Disbursement remains dormant. Production and redemption of synthetic earnings
  stay blocked; planned VND economics do not enable them.
- Subscription checkout/payment persistence remains a separate delivery scope.
  Its current integration-test catalogue is `FREE=0`, `PLUS=5,000`, and
  `PREMIUM=10,000` VND; these fixtures must not be interpreted as production
  economics.

### Operations model status

- Implemented owner-local outbox/audit tables remain service-specific.
- Generic platform audit, deletion, retention, and moderation tables are `PROPOSED`; no shared platform database exists.

## Recommended indexes and partitioning

Owner migrations contain query-driven indexes for implemented lookups, histories, slots, notifications, jobs, audit, and outbox polling. Add indexes only from observed query plans.

At capstone scale, do not partition by default. Consider owner-local partitioning only for measured high-volume audit, outbox, or notification histories. Partitioning does not replace retention/deletion.

## Data not stored in PostgreSQL

- raw journal revisions and structured provider responses: MongoDB;
- conversation messages and receipts: MongoDB;
- evaluation dataset files and private chat attachments: private object storage; specialist verification documents are not collected;
- provider secrets: secret manager/environment injection;
- rate-limit counters, WebSocket presence/routing/fan-out, short-lived delivery/idempotency state, and expiring hashed OTP challenges: Redis; none is authoritative business data and Redis is not used to cache database-query results.

## Migration rules

1. Provision the owner database, then implement each approved area in the owner-specific Liquibase or current Node.js migration history before application implementation.
2. Apply expand/migrate/contract for changes used by multiple deployed versions.
3. Never edit an applied migration; add a new migration.
4. Seed questionnaire definitions and reviewed resources through versioned reference-data migrations; introduce any future template entity only with an approved owner migration and canonical-model update.
5. Use synthetic development data only.
6. Every table and column has a useful entry in the owning service's `docs/database/postgresql/<owning-service>.md`. The same change that materially changes persisted domain structure must also update `docs/domain-model/relational/<owning-service>.sql` while preserving migrations as runtime truth. Shared entry points remain indexes; ordinary feature changes edit the owner files.

## Community direct chat (MB-685)

ADR 0042 is the explicit scoped exception to the appointment/MongoDB chat baseline above: Community owns peer direct conversations, text-free requests, privacy, retry identities and minimized outbox records in its own PostgreSQL. Existing appointment chat remains Realtime/MongoDB-owned. Liquibase 0017 and the canonical Community model define the unique ordered pair, one pending request, explicit acceptance, suppression and separate public-management/private-message revisions. Identity current-state reads precede local transactions; local blocks/restrictions serialize on sorted Community profile locks. No remote call is made while holding those transactions.

MB-685 migration 0018 adds Community-owned encrypted messages and private per-reader cursors. Content expires at its save-time 90-day cutoff and is removed by bounded owner sweeps; content-free identity records prevent late retry resurrection. Sequence allocation, idempotency and minimized outbox facts commit atomically. This is the accepted ADR 0042 exception to appointment chat storage; no canonical SQL is executed and no other owner storage is read.

MB-745 migration 0022 adds the one-way `ACTIVE` to `RETRACTED` message lifecycle
and an owner retraction instant. The same transaction removes ciphertext, retains
the original private sequence and retry identity, and writes a minimized outbox
pointer. Retraction does not touch read state or isolated report snapshots.

MB-687 adds Community Liquibase 0019: private group discriminator/name/cap, explicit invitation lifecycle, current membership epochs and deferred exactly-one-owner/cap guards. Existing direct pair identity and encrypted message storage remain Community-owned.

Group messages bind an immutable `sender_membership_id` to the exact membership
epoch validated at send time. Departure does not invalidate retained messages
for remaining viewers. Reads independently enforce the viewer's current epoch,
current account eligibility and bilateral blocks; authors cannot recover their
own previous epoch on rejoin. Direct messages keep a null membership reference.

MB-687 migration 0020 adds isolated encrypted exact-message report intake with actor/message uniqueness and rate/review indexes. No general ADMIN private-history permission is introduced.
