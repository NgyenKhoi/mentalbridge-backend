# MentalBridge Agent Rules

These instructions apply to the entire repository. Before changing application code, database migrations, API contracts, or deployment files, read the core and task-specific documents selected by `docs/agent-guides/README.md`.

## Shared repository skills

- For every implementation task, load and follow `.codex/skills/lean-task-delivery/SKILL.md` before choosing the design or verification scope.
- For every task, load and follow `.codex/skills/mentalbridge-repository-workflow/SKILL.md` before analysis, review, editing, or completion reporting.
- Also load `.codex/skills/mentalbridge-architecture/SKILL.md` for architecture, ownership, integration, safety/privacy, provider, configuration, deployment, or ADR work.
- Also load `.codex/skills/mentalbridge-data-contracts/SKILL.md` for REST/OpenAPI, Kafka/WebSocket contracts, PostgreSQL, MongoDB, migrations, persistence, or cross-language DTO work.
- Also load `.codex/skills/mentalbridge-verification-delivery/SKILL.md` before declaring work complete and before every branch, switch, stage, commit, push, issue, pull request, rebase, merge, force-push, or post-push verification action.
- Also load `.codex/skills/mentalbridge-jira-task-csv/SKILL.md` whenever creating, reviewing, or fixing Jira tasks, Sprint backlogs, estimates, Acceptance Criteria, Definition of Done, or CSV import files.
- These skills are mandatory team workflow. A short instruction such as "push" does not bypass preflight, validation, authorization, templates, or remote verification.

## Non-negotiable decisions

- REST/JSON is the only synchronous protocol for business APIs and service-to-service queries. WebSocket is allowed only between clients and `realtime-service` for chat, presence, delivery state, and live notification delivery. Do not introduce GraphQL, gRPC, or broker-based request/reply without an accepted ADR.
- Kafka is optional and is introduced only for an accepted feature that genuinely needs durable asynchronous work, independent consumers, fan-out, or replay. Local CRUD, a single-service transaction, and synchronous REST flows must not add Kafka, an outbox, broker configuration, or Kafka Testcontainers pre-emptively. When justified, Kafka carries asynchronous commands/events and is never used for synchronous queries or request/reply. See ADR 0016.
- Redis supports ephemeral realtime presence, connection/room routing, cross-instance WebSocket fan-out, rate limits, short-lived delivery/idempotency state, and expiring hashed OTP challenges. Do not use Redis as a general database-query/result cache or to store durable messages and business facts. PostgreSQL, MongoDB, and Kafka remain the durable sources.
- Every service owns its data. A service must not query another service's tables, schema, repository, ORM entity, or internal classes.
- Runtime database truth is the owner service's migration history. The read-only canonical documentation model starts at `docs/domain-model/README.md` and must never provision or migrate a database.
- Cross-service REST and message payloads are contract-first and language-neutral. OpenAPI and JSON Schema/AsyncAPI are the sources of truth.
- When a justified Kafka message is caused by a PostgreSQL state change, use a transactional outbox and idempotent consumers. Do not create an outbox merely because a table changes.
- OpenTelemetry is optional. Start with structured logs, correlation IDs, health/readiness, and focused Prometheus metrics. Add distributed tracing only when a feature has a demonstrated cross-service/provider or asynchronous diagnostic need; do not install an SDK/collector in every service by default. See ADR 0016.
- Keep safety-critical assessment, consent, booking, and risk decisions local and transactionally consistent in their owning service.
- Do not add comments that restate what production code does. Express intent with names, types, small functions, tests, and documentation. A comment is allowed only when it states, as briefly as possible, a reason the code cannot show (a provider quirk, a policy or ADR constraint, a deliberate ordering) or marks an accepted limit as `shortcut: <limit>, <when to upgrade>`. Legal headers, generated-code markers, and narrowly justified tool directives stay allowed.
- Do not report a task as complete while required tests, contract checks, migrations, or builds fail. Report an external blocker explicitly instead.

## Required delivery behavior

1. Before coding or resuming work, fetch the intended PR base and measure the feature branch against `origin/dev`. If it is behind, integrate `origin/dev` first: rebase a branch owned by one developer, or merge for a shared branch. Resolve conflicts and establish a clean baseline before editing.
2. Identify the owning module and its source of truth before coding.
3. Read the module README, requirements traceability, affected OpenAPI/event contracts, owner migrations, the current canonical domain model, and relevant domain rules.
4. Change contracts, migrations, canonical logical models, and detailed database descriptions together with implementation.
5. Test success, authorization, validation, concurrency/consistency, timeout, retry, and dependency-failure paths as applicable.
6. Immediately before commit/push or creating/updating a PR, fetch and compare with `origin/dev` again. If `dev` advanced, integrate it, resolve conflicts deliberately, rerun every affected quality gate, and review the new base-to-head diff before publishing.
7. Review the final diff against `docs/agent-guides/review-and-testing.md`.
8. Before any branch, checkout/switch, commit, push, issue, or PR action, follow `docs/agent-guides/git-collaboration.md` and the current `.github/` template.

Any pull request that adds, removes, renames, or materially changes persisted
domain data is incomplete until the relevant model under `docs/domain-model/`
and the detailed PostgreSQL/MongoDB documentation are updated in the same pull
request. Pure performance-index tuning, migration metadata, or a constraint
name-only change does not require a logical-model change.

An accepted ADR may override a repository recommendation, but it must explicitly identify the affected rule and migration/compatibility consequences.

## Code Review Rules

These rules drive the automatic Codex review on GitHub pull requests. Review logic, contracts, security and privacy, concurrency and consistency, persistence, and tests. Do not review UI/UX, visual design, copy tone, formatting, naming, or speculative refactors; CI runs format, lint, type and contract checks.

Every finding names `path:line`, the concrete input or state that fails, and the fix.

- **P0:** a security or privacy hole; data loss or corruption; a broken or incompatible REST, event or WebSocket contract; a broken safety, consent or entitlement rule (including fail-open on dependency uncertainty); a migration that is not append-only or is unsafe for the shared dev/staging databases or for code still running on `dev`; or a change that makes a required gate fail.
- **P1:** a risky path without a test (authorization, validation, conflict/concurrency, duplicate/retry, timeout or dependency failure); a database transaction held across a remote REST or provider call; a non-idempotent command or consumer; a persisted-shape change without the matching `docs/domain-model/` and `docs/database/` update; or a contract change whose frontend consumer is not named for `npm run contracts:sync`.

### Checks

- Apply the "Non-negotiable decisions" above and the review checklist in `docs/agent-guides/review-and-testing.md`.
- Ownership: no service reads another service's tables, schema, repository, entity or internal classes. For a user's own resources the account ID comes from the JWT subject, never from the request, and missing and foreign IDs return the same `*_NOT_FOUND`; only explicitly authorized ADMIN or service operations accept a target account ID.
- Contracts: OpenAPI and JSON Schema change in the same PR as the code, stay backward compatible or are versioned, and every path keeps `x-mentalbridge-status`.
- Data minimization: logs, events, outbox rows and errors carry no token, password, raw journal or chat text, assessment answers, private object URL, or payment-provider payload.
- AI never decides: AI output must not compose, select, rerank or mutate assessment, safety, SupportPlan or booking decisions.
- Service rules: the nearest service `AGENTS.md` governs files beneath it (for example the invariants in `care-service/AGENTS.md`); breaking one of them is P0.
