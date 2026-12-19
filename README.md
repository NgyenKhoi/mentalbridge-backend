# MentalBridge Backend

Backend platform for **MentalBridge (MBMS)**, a bounded mental-health screening and early-support system for Vietnamese students and young adults (18-30).

MentalBridge V1 supports two screening domains: PHQ-9 for depressive symptoms and GAD-7 for anxiety symptoms focused on generalized anxiety. It helps users complete those self-screenings, keep an emotion journal, receive AI-assisted emotion insights, follow an approved support workflow, and connect with an approved specialist. It is a screening and support product, **not a diagnosis, general mental-health assessment, emergency service, or replacement for professional treatment**.

## Review 1 Docker Compose stack

The root [`compose.yml`](compose.yml) is intentionally scoped to executable Review 1 flows rather than every planned microservice. It provides two profiles:

| Profile | Services |
| --- | --- |
| `demo` | Frontend, Identity, Care, Consultation, Community, Journal/AI, Content/Notification, Realtime, Redis, and explicit migrations against the shared dev/staging databases |
| `full-test` | Everything in `demo`, plus Realtime, its migration against the shared dev/staging MongoDB deployment, and local ephemeral Redis |

Consultation, Journal/AI and Realtime are included because entitlement-aware SupportPlan, journal-reflection and appointment-chat journeys call them directly. Eureka remains outside this stack because the current demo uses explicit container URLs. PhoBERT is an optional deferred benchmark baseline under ADR 0011 and is not a Review 1 or initial AI runtime dependency.

Keep the backend and frontend repositories as sibling directories. From this backend repository, prepare the ignored Compose environment file and local Identity keys:

```powershell
.\scripts\prepare-review1-compose-env.ps1
```

The helper generates the ignored `.env`, Identity key material, and application-only secrets without printing secret values or replacing an existing file. It deliberately does not generate or copy database credentials. Populate every cloud connection placeholder from the deployment secret source before starting Compose. To configure it manually instead, copy `.env.compose.example` to `.env`, run `scripts/generate-local-jwt-keys.ps1`, and replace every `replace-*` value. `CONTENT_DATABASE_URL`, `REALTIME_MONGODB_URI`, and `REALTIME_REDIS_URL` must contain URL-encoded passwords when a password includes reserved URL characters.

Consultation reads its service-owned database settings from the ignored root `.env` used by Compose. Journal/AI reads its shared MongoDB and encryption/HMAC settings from that root file and keeps any explicitly approved provider route in the ignored `journal-ai-service/.env` file. Compose overrides only container-internal service URLs and the container port.

To configure an approved Journal/AI provider route, copy its service example and replace the route placeholders without committing the resulting file:

```powershell
Copy-Item journal-ai-service/.env.example journal-ai-service/.env
```

Dev and staging intentionally share the current service-owned AWS RDS databases and MongoDB Atlas deployment. Compose does not create, reset, expose, or remove those durable stores. Production will use separate database endpoints and credentials when it is provisioned. Because both pre-production environments share migration history, every migration must remain forward-compatible with both running application versions.

Start the mentor-facing stack:

```powershell
docker compose --profile demo up --build -d
docker compose ps --all
```

One-shot migration jobs are expected to show `Exited (0)` after completing. The demo profile runs Content schema migrations first, then the separately tracked `migrations/review1/1_seed_review1_controlled_resource.sql` migration. It inserts the idempotent, visibly labeled Review 1 resource into the shared pre-production Content database. Future production deployment must run `npm run migrate:up` only and must not run the Review 1 seed migration. Identity writes synthetic verification links to its private volume in the default controlled-demo configuration. Retrieve the latest link without exposing the challenge in logs:

```powershell
docker compose exec identity sh -c 'ls -1t /var/lib/mentalbridge/identity-verification/*.verification-url | head -n 1 | xargs cat'
```

Then open `http://localhost:3000` and demonstrate:

```text
Register/Login -> Profile -> Consent -> PHQ-9 vi-VN -> Result -> History -> Reassessment -> Progress
Register/Login -> Journal -> Open an entry -> Request AI reflection -> View summary and signals
```

The deterministic evidence cases use the same total score with different safety-item answers:

```text
[1,1,1,1,1,1,1,1,0] -> total 8 -> MILD + NEGATIVE_SAFETY_SCREEN
[1,1,1,1,1,1,1,0,1] -> total 8 -> MILD + POSITIVE_SAFETY_SCREEN
```

The Content seed is idempotent and visibly labeled as controlled demo data; it is not production clinical approval. To exercise the infrastructure foundation too, start the superset profile:

```powershell
docker compose --profile full-test up --build -d
docker compose ps --all
```

Stop application containers while retaining the Identity verification and Redis volumes with `docker compose --profile demo down` or `docker compose --profile full-test down`. These commands do not alter the external PostgreSQL or MongoDB databases.

For an EC2 demo host, set `PUBLIC_APP_ORIGIN` and `IDENTITY_VERIFICATION_URL` to the externally reachable HTTPS origin, inject the shared pre-production database secrets, and allow that host through the RDS/Atlas network policies. Keep `SERVICE_BIND_ADDRESS=127.0.0.1`, expose only the frontend through the host firewall/reverse proxy, and replace `local-file` plus the `dev` Spring profile with an approved delivery configuration before any real-user deployment.

## Product scope

- V1 screening and post-screening support cover exactly `DEPRESSIVE_SYMPTOMS` through PHQ-9 and `ANXIETY_SYMPTOMS` through GAD-7. Another concern or instrument requires a separately approved product vertical; it is not added by extending an enum.
- End-user mobile APIs: authentication, profile, consent, journal, assessments, insights, interventions, subscriptions, consultation credits, appointments, chat, notifications, and personal trends.
- Specialist APIs: approved profile, channel-specific availability, scheduled consultation appointments, consented user data, follow-up, earnings, and provider payout history.
- Administration APIs: account/profile approval, subscription/payment/upgrade and payout reconciliation, reviewed content management, moderation, aggregated reporting, audit, retention, and AI evaluation datasets.
- AI/NLP integration: initial provider scope is Gemini and OpenAI through prompt engineering; PhoBERT is an optional deferred Vietnamese NLP benchmark baseline.
- Anonymous PHQ-9/GAD-7 screening with minimal collection and no silent linkage to a later account.

## Proposed architecture

The recommended starting point is a **small microservice landscape**, not one service per feature. Keep domain ownership explicit and split further only when deployment or team ownership justifies it.

| Component | Technology | Responsibility | Primary store |
| --- | --- | --- | --- |
| Identity Service | Spring Boot 4.x | Accounts, roles, sessions, password reset | PostgreSQL |
| Care Service | Spring Boot 4.x | Profiles, consent grants, assessments, safety/support policy, interventions, follow-up | PostgreSQL |
| Consultation Service | Spring Boot 4.x | Specialist approval/discovery, subscription/payment/upgrade, credits, scheduled consultations, earnings/provider payouts, reviews | PostgreSQL |
| Community Service | Spring Boot 4.x | Community display identity and future peer-support publication, interaction, moderation, block, and media metadata | PostgreSQL |
| Journal & AI Service | Node.js 22+, TypeScript, NestJS | Journals, LLM orchestration, analysis jobs/results, benchmark coordination | MongoDB |
| Realtime Service | Node.js 22+, TypeScript, NestJS, Socket.IO | REST message APIs, WebSocket chat/notification delivery, presence, receipts | MongoDB + Redis |
| Content & Notification Service | Node.js 22+, TypeScript, NestJS | Self-help resources, preferences, notification/provider delivery | PostgreSQL |
| PhoBERT Worker (optional/deferred) | Python | Future experimental Vietnamese NLP benchmark inference only | No authoritative business store |

ADR 0005 assigns the workbook's financial bounded context to a cohesive `billing` feature inside Consultation Service without adding another core deployable. It owns paid subscriptions, Care-to-Plus upgrades, consultation credits, specialist earnings, and payout reconciliation. Downgrade and user-initiated refund are unsupported; MoMo is the sole production payment/payout provider, while local/CI uses MoMo-shaped fakes.

ADR 0027 adds Community as an independent Spring Boot/PostgreSQL bounded context. MB-574 provides the authenticated, privacy-isolated feed and post-detail read slice; MB-576 owns bounded media upload, and MB-609 adds a versioned per-post `PROFILE`/`ANONYMOUS` author mode whose public anonymous projection cannot be linked to the Community profile. MB-575 through MB-581 deliver the remaining publication, interaction, reporting, moderation, notification-fact, and display-identity capabilities. MB-582 adds the governed active topic catalogue plus explicit bounded multi-topic discovery without mental-health profiling.

Use REST/JSON DTOs for synchronous business APIs and service-to-service queries. Spring services register with Eureka and Java consumers use OpenFeign only as a REST client adapter; discovery does not change ownership, authorization, or OpenAPI contracts. WebSocket terminates only at Realtime Service for live client chat, presence, receipts, and in-app notifications. Kafka carries durable asynchronous commands/events only for accepted features that require independent consumers, fan-out, or replay; MB-367 analysis jobs remain local MongoDB work. Redis carries only ephemeral presence, connection routing, fan-out, rate-limit, delivery/idempotency, and expiring hashed OTP state; it is not a database-query cache or business source of truth.

MB-800 adds live specialist appointment inbox invalidations through Content's
transactional outbox, Kafka, Redis and Realtime's separately named
`notification.created` event. Both `CONTENT_SPECIALIST_LIVE_RELAY_ENABLED` and
`REALTIME_SPECIALIST_LIVE_ENABLED` default to `false` in code and to `true` in
`compose.yml`, because the web bell no longer polls (fixui-1219); the relay requires
`KAFKA_BOOTSTRAP_SERVERS`, and Realtime requires the existing broker/Redis settings
plus `CONTENT_NOTIFICATION_SERVICE_URL` and the bounded
`CONTENT_NOTIFICATION_TIMEOUT_MS=2000` owner-read deadline. Content revalidates
the socket's SPECIALIST owner before emission. REST inbox state and absolute
unread counts repair missed signals; no browser receipt or replay is promised.
See [the backend delivery boundary](docs/requirements-traceability/stories/mb-800.md)
and each service README before configuring the flags. These settings do not
enable native push or backfill historical notifications.

## Core flow

```text
Questionnaire result ----> instrument + domain + instrument-specific screeningLevel
PHQ-9 item 9 -----------> independent cross-cutting safetyStatus
Approved local policy --> domain-aware SupportEvaluation and pathway
Eligible exact content -> system-proposed DRAFT SupportPlan
User-controlled choice -> revalidation -> explicit ACTIVE SupportPlan
Active paid plan -------> entitlementPlan

Reassessment:
screening comparison ----------> standardized symptom trend
consented journal revisions ---> AI contextual/emotional trend + data coverage
SupportPlan facts -------------> engagement/barriers
user input --------------------> helpfulness/reflection
four separate dimensions ------> Care-owned ReassessmentSummary
allowed alternatives ----------> user-reviewed SupportPlanReview

AI supplies supporting indicators; it must not override validated questionnaire
scoring, change safety status, invent a diagnosis, decide clinical improvement,
choose plan eligibility, or create/change a SupportPlan. The four reassessment
dimensions are never collapsed into a combined mental-health improvement score.
```

The SupportPlan lines are executable through deterministic paid draft creation,
bounded admitted-choice replacement, explicit activation, and authoritative
current-plan reload. Pause/resume, completion, replacement, activity tracking,
and specialist-proposed changes remain separately gated.

Safety handling must be deterministic, immediate, auditable, non-paywalled, and usable even if optional AI or messaging dependencies are unavailable. MentalBridge has no hotline catalogue and must not hard-code unverified emergency numbers or facility claims in prompts or application code. See [ADR 0009](docs/adr/0009-care-screening-safety-and-support-boundaries.md), its [two-domain SupportPlan amendment](docs/adr/0012-two-domain-screening-and-system-proposed-support-plans.md), the [SupportPlan policy freeze](docs/adr/0013-freeze-support-plan-policy-v1.md), and the [policy register](docs/policies/README.md).

## Repository documentation

- [Domain and use cases](docs/domain-and-use-cases.md)
- [Two-domain screening and system-proposed SupportPlan decision](docs/adr/0012-two-domain-screening-and-system-proposed-support-plans.md)
- [Frozen SupportPlan policy v1](docs/policies/support-plan-policy-v1.md)
- [Requirements traceability by story, including the capstone registration and 162-function WBS](docs/requirements-traceability.md)
- [Per-module business, use-case, implementation and task specifications](docs/modules/README.md)
- [Architecture](docs/architecture.md)
- [Node.js service stack](docs/nodejs-service-stack.md)
- [Sprint 1 backend backlog guide](docs/sprint-1-backlog-guide.md)
- [PhoBERT optional benchmark baseline ADR](docs/adr/0011-defer-phobert-optional-benchmark-baseline.md)
- [NestJS service framework ADR](docs/adr/0006-nestjs-nodejs-service-framework.md)
- [Eureka discovery and OpenFeign ADR](docs/adr/0002-eureka-discovery-and-openfeign-clients.md)
- [Kiến trúc module microservices và ngôn ngữ đã chốt](docs/microservice-module-suggestions.md)
- [Engineering rules](docs/engineering-rules.md)
- [Mandatory agent workflow and review guide](docs/agent-guides/README.md)
- [Sprint 2 integrated journey and release evidence](docs/sprint-2-integrated-release-evidence.md)
- [MB-379 appointment decisions and expiry evidence](docs/mb-379-appointment-decisions-evidence.md)
- [PostgreSQL data model](docs/database/postgresql.md)
- [MongoDB collections](docs/database/mongodb.md)
- [Canonical domain model — start here for entities and diagrams](docs/domain-model/README.md)
- [Canonical non-executable PostgreSQL logical models by service](docs/domain-model/relational/README.md) — owner namespaces are visual only; each module deploys to its own database/default `public` schema
- [Canonical MongoDB logical model](docs/domain-model/document/mongodb-logical-model.md)
- [PostgreSQL field data dictionary by service](docs/database/postgresql-field-data-dictionary.md)

## Delivery roadmap

| Iteration | Outcome |
| --- | --- |
| 1 - Screening foundation | Identity, profile/consent, anonymous and authenticated PHQ-9/GAD-7, journal CRUD, admin login |
| 2 - Insight and intervention | Asynchronous journal analysis, deterministic safety/support policy, approved resources and safety guidance |
| 3 - Human support and premium access | Specialist approval/profile, subscription/payment, consultation credits, availability, booking, consented access, chat, reviews, follow-up, notifications |
| 4 - Governance and research | Administration, payout history/reconciliation, moderation, deletion/retention, audit, reporting, dataset import, configured-provider benchmark, and optional PhoBERT baseline |

## Technology baseline

- Java 21+, Spring Boot 4.x, Spring Security Resource Server, Spring Data, Liquibase, OpenAPI
- Eureka for Spring service discovery; OpenFeign plus Resilience4j for Java owner-to-owner REST clients
- Node.js 22 or newer + strict TypeScript + NestJS 11 for Journal/AI, Realtime, and Content/Notification
- Python only if the optional PhoBERT inference worker later passes ADR 0011's activation gate
- PostgreSQL for transactional and relational data
- MongoDB for journal text, chat messages, and variable AI/evaluation payloads
- Kafka for durable asynchronous commands/events; Redis for bounded ephemeral realtime/OTP coordination, not database-query caching
- `migrate-mongo` for MongoDB migrations; Cloudinary private/authenticated storage; Brevo transactional email API
- Docker Compose for local development; GitHub Actions basic CI is introduced after the current bootstrap integration is stable

Pull requests targeting `dev` and pushes to `dev` run the backend service matrix, repository policy, Compose topology validation, and the stable `quality-gate` aggregate check.
- OpenTelemetry-compatible traces, Prometheus metrics, Grafana dashboards, structured JSON logs

The current Review 1 Compose stack runs application services and local ephemeral Redis while using the shared dev/staging PostgreSQL and MongoDB cloud data plane. Disposable integration tests continue to provision isolated databases through Testcontainers. Kubernetes, a service mesh, distributed secrets platforms, and multiple observability products are outside the initial scope unless the team can demonstrate a concrete requirement.

### Local Docker infrastructure

The repository includes a secrets-free infrastructure stack for local
development and service integration tests:

```powershell
.\scripts\docker-local.ps1 up
.\scripts\docker-local.ps1 status
.\scripts\docker-local.ps1 logs
.\scripts\docker-local.ps1 down
```

Start Docker Desktop first and wait until `docker info` succeeds. The compose
file exposes separate PostgreSQL databases for Identity, Care,
Content/Notification, and Community, plus MongoDB, Redis, and single-node Kafka. The passwords
are local-only development values and must never be reused outside this stack.

Spring integration tests use Testcontainers and start isolated temporary
containers automatically; the Docker daemon is the only required integration
test prerequisite. The compose stack is useful for manually running services
against stable local infrastructure and is not a production deployment.

## Status

This repository is currently in the design/bootstrap phase. The source requirements are the capstone registration document and project-tracking workbook at the repository root. The documentation here turns those inputs into an implementable backend baseline; API contracts and migrations remain the source of truth once implementation begins.

## License

See [LICENSE](LICENSE).
