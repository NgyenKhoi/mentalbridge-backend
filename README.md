<div align="center">

<img src="https://raw.githubusercontent.com/NgyenKhoi/mentalbridge-frontend/main/mentalbridge/public/mam/mam-v03-idle.svg" alt="Mầm, the MentalBridge companion" width="140">

# MentalBridge

### Intelligent Mental Health Screening and Early Intervention System Using AI

*Hệ thống thông minh sàng lọc sớm và can thiệp sức khỏe tâm thần dựa trên AI*

[![Java 21](https://img.shields.io/badge/Java-21-2F5A53?style=flat-square&logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot 4](https://img.shields.io/badge/Spring_Boot-4-2F5A53?style=flat-square&logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![NestJS](https://img.shields.io/badge/NestJS-Node_22-2F5A53?style=flat-square&logo=nestjs&logoColor=white)](https://nestjs.com/)
[![Kafka](https://img.shields.io/badge/Apache_Kafka-outbox-2F5A53?style=flat-square&logo=apachekafka&logoColor=white)](https://kafka.apache.org/)
[![Claude on Bedrock](https://img.shields.io/badge/Claude_Sonnet_4.6-AWS_Bedrock-D9A35B?style=flat-square&logo=amazonwebservices&logoColor=white)](https://aws.amazon.com/bedrock/)
[![LiveKit](https://img.shields.io/badge/LiveKit-voice-D9A35B?style=flat-square)](https://livekit.io/)
[![Website](https://img.shields.io/badge/Website-mentalbridge.online-5B7C99?style=flat-square)](https://mentalbridge.online)

**[Features](#-features)** · **[Architecture](#-architecture)** · **[Getting started](#-getting-started)** · **[Documentation](#-documentation)** · **[Frontend repo](https://github.com/NgyenKhoi/mentalbridge-frontend)**

</div>

---

MentalBridge is a consent-based mental-health screening and early-support platform for Vietnamese students and young adults. Users screen themselves with the standardized **PHQ-9** and **GAD-7** questionnaires, receive reviewed guidance and an ongoing support plan, keep a private journal with optional AI reflection, talk with **Mầm**, the AI companion, join a moderated peer community and book online consultations with approved specialists.

This repository holds the **backend services, API contracts and architecture decisions**. The web and mobile clients live in [mentalbridge-frontend](https://github.com/NgyenKhoi/mentalbridge-frontend).

> [!IMPORTANT]
> MentalBridge is a screening and early-support product. It does **not** provide a medical diagnosis, psychiatric evaluation, emergency service or treatment, and it does not replace professional care.

<div align="center">
  <img src="https://raw.githubusercontent.com/NgyenKhoi/mentalbridge-frontend/main/mentalbridge/docs/evidence/mb-775-mam-light-desktop-1440.png" alt="MentalBridge member home: today's next step from the support plan and the daily emotion check-in" width="860">
  <br>
  <sub>Member home: the next step from the SupportPlan and the daily emotion check-in.</sub>
</div>

## ✨ Features

<table>
<tr>
<td width="50%" valign="top">

**🩺 Screening and safety**
PHQ-9 and GAD-7 scored on the server, separate severity bands, a combined screening meaning, history and reassessment. An immediate safety flow and Safety Directory open when PHQ-9 item 9 is positive or the user asks for help now, without depending on AI.

</td>
<td width="50%" valign="top">

**🌱 Support Guide and SupportPlan**
A reviewed one-time Support Guide for every tier. PLUS and PREMIUM users get a persistent SupportPlan with actions, schedules, occurrences, engagement tracking and reassessment. Care validates every plan change and the user confirms it.

</td>
</tr>
<tr>
<td valign="top">

**📔 Journal and emotion check-in**
Private journal entries, daily emotion check-ins, Look Back insights and progress views.

</td>
<td valign="top">

**🤖 Mầm AI companion**
Consent-gated journal reflection and a text and voice companion (LiveKit) on Claude Sonnet 4.6 via AWS Bedrock, with entitlement-based routing and quotas.

</td>
</tr>
<tr>
<td valign="top">

**🧑‍⚕️ Specialist consultation**
Discovery, availability, booking with service credits, accept/decline, consultation brief, 60-minute in-app chat or video call, session summary, ratings and disputes.

</td>
<td valign="top">

**💳 Subscriptions and payments**
FREE, PLUS and PREMIUM plans, PayOS VietQR checkout, a service-credit ledger, specialist earnings and payouts.

</td>
</tr>
<tr>
<td valign="top">

**💬 Community**
Peer-support feed with posts, comments, reactions, topics, anonymous posting, direct and group chat, reporting and moderation, kept apart from screening, journal and AI data.

</td>
<td valign="top">

**🔔 Notifications and administration**
In-app inbox, email and push reminders, achievements and preferences. Admin tools for accounts, specialist verification, content, moderation, appointments, disputes, payments, payouts, reports and audit.

</td>
</tr>
</table>

<div align="center">

**AI understands and supports · Care decides · the user confirms**

<sub>AI never decides screening results, safety routing, eligibility, credits or plan changes.</sub>

</div>

## 🏗️ Architecture

Every service owns its data. Clients call services over REST/JSON, WebSocket traffic terminates only at the Realtime service, and Kafka with a transactional outbox carries asynchronous events where independent consumers are needed.

```mermaid
flowchart LR
  web["🖥️ Web<br/>Next.js 16 + BFF"]
  mobile["📱 Mobile<br/>Expo / React Native"]

  subgraph backend["MentalBridge backend"]
    direction TB
    identity["Identity"]
    care["Care"]
    consultation["Consultation"]
    community["Community"]
    journal["Journal & AI"]
    content["Content & Notification"]
    realtime["Realtime"]
    voice["AI Voice Agent"]
    kafka[("Kafka<br/>outbox events")]
  end

  web -->|REST| backend
  mobile -->|REST| backend
  web <-->|WebSocket| realtime
  mobile <-->|WebSocket| realtime
  journal --> bedrock["☁️ Claude Sonnet 4.6<br/>AWS Bedrock"]
  voice <--> livekit["🎙️ LiveKit Cloud"]
  consultation --> payos["💳 PayOS"]
  care -.-> kafka
  community -.-> kafka
  realtime -.-> kafka
  kafka -.-> content
  kafka <-.-> consultation
  kafka <-.-> identity
```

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

<details>
<summary><b>🧰 Full technology list</b></summary>

<br>

| Area | Technology |
| --- | --- |
| Services | Java 21, Spring Boot 4, Liquibase, Node.js 22+, NestJS, Socket.IO |
| Data and messaging | PostgreSQL, MongoDB, Redis, Apache Kafka (transactional outbox), Eureka |
| Contracts | OpenAPI, AsyncAPI, WebSocket contracts shared with the frontend |
| AI and voice | AWS Bedrock (Claude Sonnet 4.6), LiveKit Cloud |
| Integrations | PayOS, Brevo, Cloudinary |
| Delivery | Docker Compose, Nginx, AWS EC2, GitHub Actions |
| Testing | JUnit, Testcontainers, Vitest, Playwright |

</details>

## 📁 Repository layout

```text
mentalbridge-backend/
├── identity-service/                 Spring Boot · accounts, roles, sessions
├── care-service/                     Spring Boot · screening, safety, SupportPlan
├── consultation-service/             Spring Boot · specialists, appointments, billing
├── community-service/                Spring Boot · feed, chat, moderation
├── journal-ai-service/               NestJS · journal, check-ins, AI companion
├── content-notification-service/     NestJS · resources, notifications, reminders
├── realtime-service/                 NestJS · chat, presence, live delivery
├── ai-voice-agent/                   LiveKit Agents · voice pipeline
├── contracts/                        OpenAPI, event and WebSocket contracts
├── docs/                             Blueprint, ADRs, policies, domain model, database
├── scripts/                          Local setup and maintenance scripts
└── compose.yml, docker-compose.*.yml Docker Compose stacks
```

## 🚀 Getting started

**Requirements:** Docker Desktop, Java 21 and Node.js 22 or newer.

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

> [!WARNING]
> The root [`compose.yml`](compose.yml) runs the full demo stack (`demo` and `full-test` profiles) against the **shared dev/staging databases**. Prepare the ignored environment file with `.\scripts\prepare-review1-compose-env.ps1` (it generates in-stack credentials and keys), set every key it lists from the deployment secret source, and read the service READMEs before starting it. Never use that stack to reset or seed shared data.

## 📚 Documentation

| Topic | Document |
| --- | --- |
| Product rules | [Current product blueprint](docs/CURRENT_PRODUCT_BLUEPRINT.md) |
| System design | [Architecture](docs/architecture.md) · [Architecture decision records](docs/adr/README.md) |
| Business policy | [Policy register](docs/policies/README.md) |
| Data | [Canonical domain model](docs/domain-model/README.md) |
| Interfaces | [API and event contracts](contracts/README.md) |
| Requirements | [Requirements traceability](docs/requirements-traceability.md) |
| Ways of working | [Engineering rules](docs/engineering-rules.md) · [Contributor and agent workflow](docs/agent-guides/README.md) |

## 🌱 Project status

MentalBridge is in active development and is maintained by Vũ Hữu Nguyên Khôi.

| | |
| --- | --- |
| Website | [mentalbridge.online](https://mentalbridge.online) |
| Contact | [hello@mentalbridge.online](mailto:hello@mentalbridge.online) |
| Earlier contributions | Credited in the Git history |

## 📄 License

See [LICENSE](LICENSE).

<div align="center">
<sub>Made with care for MentalBridge 🌱</sub>
</div>
