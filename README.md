# MentalBridge (MBMS)

**Intelligent Mental Health Screening and Early Intervention System Using AI**
(*Hệ thống thông minh sàng lọc sớm và can thiệp sức khỏe tâm thần dựa trên AI*)

MentalBridge is a consent-based mental-health screening and early-support platform for Vietnamese students and young adults. Users screen themselves with the standardized PHQ-9 and GAD-7 questionnaires, receive reviewed guidance and an ongoing support plan, keep a private journal with optional AI reflection, talk with the Mầm AI companion, join a moderated peer community and book online consultations with approved specialists.

This repository holds the backend services, API contracts and architecture decisions. The web and mobile clients live in [mentalbridge-frontend](https://github.com/NgyenKhoi/mentalbridge-frontend).

> MentalBridge is a screening and early-support product. It does **not** provide a medical diagnosis, psychiatric evaluation, emergency service or treatment, and it does not replace professional care.

## Capstone project

| | |
| --- | --- |
| Course | SEP490 Capstone Project, Software Engineering, Fall 2026 |
| Supervisor | Lê Thị Bích Tra |
| Team | Vũ Hữu Nguyên Khôi (leader), Trần Hồ Thảo Nguyên, Phan Thị Ngọc Quyên, Nguyễn Hữu Hoàng Vũ, Nguyễn Phương Thảo |
| Project tracking | Jira project `MB` |

## Main features

- **Accounts and access**: Member and Specialist registration with email verification, Google sign-in, JWT sessions, role-based access (Member, Specialist, Administrator) and anonymous screening for guests.
- **Screening**: PHQ-9 and GAD-7 scored on the server, with separate severity bands, a combined screening meaning, history and reassessment.
- **Safety**: an immediate safety flow and Safety Directory when PHQ-9 item 9 is positive or the user asks for help now. The flow does not depend on AI.
- **Support Guide and SupportPlan**: a reviewed one-time Support Guide for every tier; for PLUS and PREMIUM users, a persistent SupportPlan with actions, schedules, occurrences, engagement tracking and reassessment. Care validates every plan change and the user confirms it.
- **Journal and emotion check-in**: private journal entries, daily emotion check-ins, Look Back insights and progress views.
- **AI assistance**: consent-gated journal reflection and the Mầm AI companion (text, and voice through LiveKit) on Claude Sonnet 4.6 via AWS Bedrock, with entitlement-based routing and quotas. AI only supports: it never decides screening results, safety routing, eligibility, credits or plan changes.
- **Specialist consultation**: specialist discovery, availability, booking with service credits, accept/decline decisions, consultation brief, 60-minute in-app chat or video call, session summary, ratings and disputes.
- **Subscriptions and payments**: FREE, PLUS and PREMIUM plans, PayOS VietQR checkout, service-credit ledger, specialist earnings and payouts.
- **Community**: peer-support feed with posts, comments, reactions, topics, anonymous posting, direct and group chat, reporting and moderation, kept separate from screening, journal and AI data.
- **Notifications**: in-app inbox, appointment reminders by email and push, achievements and notification preferences.
- **Administration**: accounts, specialist verification, content, moderation, appointments, disputes, payments, payouts, reports and audit.

The guiding rule for every AI feature is: **AI understands and supports, Care decides, the user confirms.**

## Architecture

MentalBridge is a microservice system in which every service owns its data. Clients call services over REST/JSON; WebSocket traffic terminates only at the Realtime service; Kafka with a transactional outbox carries asynchronous events where independent consumers are needed.

| Service | Technology | Responsibility | Store |
| --- | --- | --- | --- |
| [Identity](identity-service/) | Spring Boot 4, Java 21 | Accounts, roles, sessions, verification, password reset, audit | PostgreSQL |
| [Care](care-service/) | Spring Boot 4, Java 21 | Profile, consent, PHQ-9/GAD-7, safety, support evaluation, Support Guide, SupportPlan, reassessment | PostgreSQL |
| [Consultation](consultation-service/) | Spring Boot 4, Java 21 | Specialists, availability, appointments, consultations, disputes, subscriptions, credits, PayOS billing, earnings, payouts | PostgreSQL |
| [Community](community-service/) | Spring Boot 4, Java 21 | Feed, posts, comments, reactions, topics, circles, direct/group chat, moderation | PostgreSQL |
| [Journal & AI](journal-ai-service/) | NestJS, TypeScript | Journal, emotion check-ins, AI reflection, AI companion, model routing, benchmarks | MongoDB |
| [Realtime](realtime-service/) | NestJS, Socket.IO | Chat, presence, receipts and live notification delivery | MongoDB, Redis |
| [Content & Notification](content-notification-service/) | NestJS, TypeScript | Self-help resources, achievements, notifications, reminders, preferences | PostgreSQL |
| [AI Voice Agent](ai-voice-agent/) | LiveKit Agents, TypeScript | Voice pipeline for the Mầm companion | — |

The web client is a Next.js 16 application with a same-origin BFF; the mobile client is an Expo / React Native application. Both are in the [frontend repository](https://github.com/NgyenKhoi/mentalbridge-frontend).

**Technology**: Java 21, Spring Boot 4, Liquibase, Node.js 22+, NestJS, PostgreSQL, MongoDB, Redis, Apache Kafka, Eureka, OpenAPI/AsyncAPI contracts, AWS Bedrock (Claude Sonnet 4.6), LiveKit Cloud, PayOS, Brevo, Cloudinary, Docker Compose, Nginx, AWS EC2, GitHub Actions, JUnit, Testcontainers, Vitest and Playwright.

## Repository layout

| Path | Content |
| --- | --- |
| `*-service/`, `ai-voice-agent/` | Service source, tests, migrations and per-service README |
| [`contracts/`](contracts/) | OpenAPI, event and WebSocket contracts shared with the frontend |
| [`docs/`](docs/) | Product blueprint, architecture, ADRs, policies, domain model and database documentation |
| `scripts/` | Local setup and maintenance scripts |
| `compose.yml`, `docker-compose.*.yml` | Docker Compose stacks |

## Getting started

Requirements: Docker Desktop, Java 21 and Node.js 22 or newer.

Start disposable local infrastructure (PostgreSQL databases, MongoDB, Redis and Kafka):

```powershell
.\scripts\docker-local.ps1 up
.\scripts\docker-local.ps1 status
```

Run a service's tests from its directory:

```powershell
.\mvnw.cmd test          # Spring Boot services
npm ci; npm test         # NestJS services
```

Spring integration tests start their own containers through Testcontainers, so a running Docker daemon is enough.

The root [`compose.yml`](compose.yml) runs the full demo stack (`demo` and `full-test` profiles) against the **shared dev/staging databases**. Prepare the ignored environment file with `.\scripts\prepare-review1-compose-env.ps1`, fill in the secrets from the deployment secret source, and read the service READMEs before starting it. Never use that stack to reset or seed shared data.

## Documentation

- [Current product blueprint](docs/CURRENT_PRODUCT_BLUEPRINT.md)
- [Architecture](docs/architecture.md)
- [Architecture decision records](docs/adr/README.md)
- [Policy register](docs/policies/README.md)
- [Canonical domain model](docs/domain-model/README.md)
- [API and event contracts](contracts/README.md)
- [Requirements traceability](docs/requirements-traceability.md)
- [Engineering rules](docs/engineering-rules.md)
- [Contributor and agent workflow](docs/agent-guides/README.md)

## License

See [LICENSE](LICENSE).
