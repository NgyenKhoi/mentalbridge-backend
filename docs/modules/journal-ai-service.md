# Journal/AI Service specification

## Business boundary

Journal/AI owns encrypted journal entries/revisions, AI conversations,
structured analysis results, analysis-job orchestration, provider provenance,
governed dataset metadata/samples, and benchmark coordination. Consultation
provides versioned package entitlement; Care remains the consent, safety,
Support Guide, SupportPlan, eligibility, and confirmation authority.

## Current two-level consent boundary (MB-806)

[ADR 0050](../adr/0050-two-level-ai-consent.md) is the prospective authority.
Existing current `AI_PROCESSING` v2 remains L1 for actively sent content and
eligible bounded conversational memory. `AI_CONTEXT_PROCESSING` v1 is independent
L2, effective only with L1 and never backfilled. Exact/longitudinal analysis,
Care evidence reuse, personal context selection/fetch, plan companion, saved-brief
AI draft, Guide phrasing and emotion projection all require L2 before personal
source access and immediately before every provider attempt, including retries.

The single strict Care snapshot adapter forwards an ephemeral verified bearer.
Unknown/malformed/inconsistent or unavailable authority fails closed with
`CONSENT_UNAVAILABLE` (chat retains `CONSENT_OR_ENTITLEMENT_UNAVAILABLE`);
the caller's own invalid bearer retains `401`. No grant
cache, shadow consent, persisted bearer, saved prompt or new retry is added.
Chat requires L1 at request and final attempt. Known L2-off skips personal
assembly and excludes complete personal-kind pairs before decryption; loss
during assembly discards all personal input and rebuilds plain input under the
final successful read. New labels union fetched and retained-history kinds.
New conversations select no source; saved preferences require fresh L2 and
source checks, while clearing stays available. Existing history remains readable
and immutable. Deterministic Guide/plan fallbacks stay available without consent.
Voice remains L1 plus separate Voice v2 with unchanged empty-kind handoff limits.

## MB-810 encrypted TEXT conversation titles

The [ADR 0021 title amendment](../adr/0021-ai-companion-conversation-and-quota.md#mb-810-title-amendment--owner-decision-2026-11-06)
records the owner's 2026-11-06 decisions. The first committed reply may initialize
an empty/default TEXT conversation from the same v1/v2 structured output, with
no second provider call. A usable topic title has at most six words and 80
Unicode code points after whitespace normalization; missing or invalid titles
fall back to the first 40 code points of the outer-trimmed first user message.
Manual and explicit-create titles allow 1–80 code points after outer trim,
without the six-word limit. Existing custom titles and populated legacy history
are preserved.

Prompt guidance forbids crisis/diagnosis labels and grants no safety authority;
provider `NONE` is not proof of safety. The owner accepted that a risky first
message may appear through the fallback. `MB-810-CARE-SAFETY-TITLE` defers a
neutral dated override until a trusted current-turn Care safety source exists.
No detector or inferred safety flag is introduced.

Titles use optional `encryptedTitle` with existing AES-GCM keys and a distinct
title AAD; the required legacy `title` remains neutral on new writes. Only absent
envelopes fall back to legacy plaintext. Corrupt envelopes display neutral and
remain replaceable using their derived opaque `titleVersion`. Owner-filtered
list/detail and successful sends expose title metadata; post-success hydration
failure omits both send metadata fields without losing the answer or quota.

Owner-only `PUT /api/v1/ai-companion/conversations/{conversationId}/title`
requires `Idempotency-Key` and a strong quoted title-state `If-Match`. A title CAS
and completed encrypted rename result share the existing Mongo transaction and
command collection. Exact retries return the original title/version; changed
input yields `409 IDEMPOTENCY_KEY_REUSED`, stale state yields
`412 CHAT_TITLE_VERSION_CONFLICT`, and uncertain persistence yields
`503 CHAT_TITLE_UNAVAILABLE`. Rename requires no consent, entitlement, provider,
quota or rate work. Manual rename permanently prevents auto initialization.

Migration 018 is the sole additive strict/error validator-only `collMod`, as
authorized on 2026-11-06. Deploy it before title-writing code; it rewrites no
documents and changes no index or required field. Down refuses while encrypted
titles exist and otherwise restores 017; retain compatible readers on rollback.
No shared Mongo execution is authorized. OpenAPI `1.19.0` is additive on `/api/v1`;
MB-811 consumer ngocquyen synchronizes contracts and revalidates overlapping
send/rename responses because send metadata is current-at-read while rename
retry metadata is historical.

## Use cases and acceptance

| Capability             | Main behavior                                                                                                                                | Acceptance                                                                                                                                                                                              |
| ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Journal                | Create, read, edit/revise, list and delete private entries with an intentional mood check-in                                                 | Owner authorization; bounded cursor history; encrypted per-revision mood and content; edits create revisions and invalidate current analysis; no plaintext logs/indexes                                 |
| AI Companion analysis  | On explicit user request, check current consent, create one job for an exact journal revision, invoke one provider, and normalize the result | `202` asynchronous job; idempotent duplicate; one bounded retry only for 429/5xx/transport; no cross-provider fallback; journal remains readable on failure                                             |
| AI chat and quota      | Route server-authorized package/model/quota policy and return assistant responses                                                            | `FREE` defaults to five delivered responses/day; `PLUS` has higher quota and may share its model; `PREMIUM` may use a stronger model with no displayed daily cap but retains token/rate/fair-use limits |
| Longitudinal context   | Compare exact consented journal revisions across bounded periods and return contextual/emotional changes plus data coverage                  | Only available-entry claims; sparse/imbalanced evidence returns `INSUFFICIENT_DATA`; no clinical improvement conclusion or combined score                                                               |
| SupportPlan Companion  | Validate one user-initiated v1 intent and exact minimized Care-approved context, then return bounded phrasing or deterministic copy          | Closed allowlist; current AI consent before provider use; timeout/quota/malformed/policy failures fall back locally; no storage or Care/source mutation                                                  |
| Governed accompaniment | Explain approved content, guide an approved activity, surface reassessment context, and phrase an approved reminder                          | AI cannot score, diagnose, decide safety/eligibility, schedule reminders, own state, mutate a SupportPlan, or prescribe; Care decides and the user confirms                                             |
| Specialist read        | Return only entries/indicators allowed by a current Care decision                                                                            | Exact subject/scope/range/entry authorization; fail closed; minimized audited response                                                                                                                  |
| Dataset governance     | Import licensed de-identified datasets and immutable versions                                                                                | Production journals excluded by default; private assets; validation rejects label/schema/leakage violations                                                                                             |
| Benchmark              | Run the same split/config through configured providers; start with OpenAI and Gemini, with PhoBERT optional later                            | Reproducible versions/split; per-class metrics, latency, errors and cost; retry never duplicates predictions; no dependency on the deferred worker                                                      |

## Implementation design

- Feature slices: `journals`, `ai-chat`, `quota`, `analysis-jobs`,
  `llm-providers`, `analysis-results`, `longitudinal-analysis`, `datasets`,
  `benchmarks`, `consented-access`.
- Runtime: Node.js 22 or newer, strict TypeScript, NestJS 11, Zod, official MongoDB driver, `migrate-mongo`, Pino, OpenTelemetry, Vitest, and Testcontainers as defined in `docs/nodejs-service-stack.md`.
- Define OpenAPI, provider output schema, and MongoDB validation/migrations before handlers. TypeScript strict plus runtime validation is mandatory. Add Kafka schemas only for a separately accepted publication feature; MB-367 has none.
- Use MongoDB for every Journal/AI operational aggregate. Analysis workers use atomic claim and bounded leases; future publication requires a Mongo-owned outbox or another accepted recoverable design.
- AI adapters receive minimized decrypted content only for the approved operation; raw provider responses and hidden reasoning are never persisted.
- Support Guide phrasing accepts only Care-approved Vietnamese copy, rechecks
  effective L2 `AI_CONTEXT_PROCESSING` consent using the forwarded user bearer, and returns
  structured provider/model/prompt provenance. It cannot receive raw
  assessment answers or change Care-owned safety, resource, eligibility, or
  action decisions; Care retains its exact approved copy on every failure.
- SupportPlan Companion accepts only the exact ADR 0040 v1 intent envelope,
  requires both the Care service credential and forwarded USER bearer, rejects
  unknown fields and mismatched surface/intent/context variants before consent
  or provider access, and returns a closed bounded deterministic template for
  missing consent, timeout, quota, unavailable provider, malformed output or
  policy rejection. Progress guards preserve ordered counts and partial-data
  meaning. Provider output contains text only; navigation is copied from the
  validated deterministic context, and the endpoint exposes no command or
  persistence boundary.
- The normalized result follows `MB-AI-COMPANION-001`: optional summary/sentiment, context and emotion indicators, themes, preferences, barriers, `modelConfidence`, one allow-listed `suggestedAction`, and complete provider/model/prompt/schema provenance.
- Longitudinal results retain exact source revisions, bounded periods, comparison direction, coverage sufficiency, and provenance. Journal/AI supplies this non-standardized evidence to Care; Care composes the four-dimensional Reassessment Summary and owns every SupportPlan decision.
- ADR 0017 package routing is server-side and versioned. AI may accompany a
  plan, reassessment, or approved reminder wording but never owns those states
  or bypasses user confirmation.
- MB-369 resolves the current package through Consultation using the forwarded
  end-user bearer, snapshots a versioned workload route on the first provider
  attempt, and rejects dependency uncertainty or route-changing entitlement
  changes. `FREE` and `PLUS` share the v1 baseline route; `PREMIUM` may use a
  stronger approved route. No client tier, direct Consultation database read,
  or automatic cross-provider fallback is permitted.
- Gemini, OpenAI, and Bedrock adapters, exact-revision prompt registry, synthetic
  benchmark harness, and benchmark metadata remain provider-neutral. Real
  execution needs explicit credentials/configuration and an approval version;
  deterministic fake execution remains mandatory for local/test/CI.
- Initial AI provider and benchmark work remains provider-neutral but does not require `phobert-worker`; ADR 0011 defines the separate activation gate for that optional baseline.

## Ordered tasks

- [x] JAI-01 Scaffold the NestJS/TypeScript service with feature modules, typed configuration, health/readiness, lint, test, and build commands.
- [ ] JAI-02 Resolve journal retention/encryption plus dataset license/edit and benchmark label policies; AI provider/result retention is fixed by ADR 0015.
- [ ] JAI-03 Define journal/AI Companion analysis/dataset/benchmark OpenAPI and the ADR 0015 normalized provider-result schema. The exact-revision request/status/result slice is complete; dataset and benchmark contracts remain deferred.
- [ ] JAI-04 Define analysis command/result schemas and Care consent/structured-indicator contracts. Exact-revision, longitudinal, and Care L1/L2 consent contracts are complete; specialist-sharing remains deferred.
- [x] MB-370 provides an internal ConsultationBrief suggestion boundary with exact minimized sources, current consent/entitlement/provider checks, strict editable output, and no persistence or specialist delivery.
- [x] MB-649 implements bounded SupportPlan Companion message orchestration, deterministic fallback, provider output guards, safe telemetry, and the callable v1 REST contract without persistence or mutation authority.
- [ ] JAI-05 Add `migrate-mongo` validators/indexes for journal, job, result, dataset, and benchmark collections plus data documentation. Journal, exact-revision and longitudinal job/result, and MB-369 synthetic benchmark metadata collections are complete; general dataset import remains deferred.
- [x] JAI-06 Implement encrypted journal revisions, authorization, pagination and deletion.
- [ ] JAI-07 Implement consent-gated idempotent analysis orchestration, adapters, bounded retry and reconciliation. MB-367 completes the exact-revision job runtime; MB-369 adds gated Gemini/OpenAI adapters and entitlement routing; MB-568 adds Bedrock Converse behind the same single-provider boundary. An accepted real route and broader reconciliation remain deferred until benchmark approval.
- [ ] JAI-08 Implement dataset import/versioning and reproducible benchmark coordination. MB-369 completes the exact-revision synthetic harness and MB-568 adds Bedrock as a third optional candidate; general governed dataset import remains deferred.
- [ ] JAI-09 Verify malformed AI output, prompt injection boundary, timeout/cost limit, duplicates/reordering, cross-store recovery and deletion.
- [ ] JAI-10 Add observability/configuration, module README, and pass Node/contract/Mongo gates. Journal/AI is Mongo-only and has no PostgreSQL gate.

## MB-371 delivery boundary

MB-371 adds owner-scoped idempotent longitudinal jobs over two equal 7-31 day
periods. Journal/AI selects at most 50 active current revisions per period,
persists the exact selected versions, rechecks effective L2 `AI_CONTEXT_PROCESSING` consent before
provider execution, and uses the existing entitlement-aware single-provider
route with one bounded retry. At least three entries per period and a maximum
2:1 count ratio are required for a directional comparison; otherwise every
exposed change direction is `INSUFFICIENT_DATA`.

Migration `009_longitudinal_context_analysis.cjs` owns the job/result validators
and indexes. Deleting any source journal deletes dependent longitudinal jobs
and results; a source revised before execution fails without substituting the
new revision. The owner job endpoint and minimized
`REASSESSMENT_SUMMARY` Care read return exact source versions, coverage, safe
normalized evidence, and provenance without raw text. MB-386 implements Care
composition with Care's bounded sub-three-second consumer budget; MB-371 does not
create a frontend screen or a combined improvement score.

Implementation decisions, exact verification commands, and evidence
classification are recorded in
[MB-371 bounded longitudinal journal context evidence](../story-mb-371-longitudinal-context-evidence.md).

## MB-236 delivery boundary

MB-236 delivers JAI-06 plus the journal-only portions of JAI-03 and JAI-05 for create/list/detail/revise/delete. The broader JAI-03 and JAI-05 items remain open because analysis, datasets, and benchmarks are not part of that delivery. It does not call an AI provider, create analysis jobs, publish analysis events, import datasets, or run benchmarks.

## MB-367 delivery boundary

MB-367 adds the backend-only exact-revision slice: Care-owned
`AI_PROCESSING` consent, the Journal/AI request/status contract, MongoDB job
and normalized-result collections, atomic leased claims, one bounded retry,
deletion/stale coupling, and a deterministic fake provider. The verified
end-user bearer is forwarded to Care at request time and immediately before
each provider attempt, retained only in worker memory, and never persisted or
logged. Frontend disclosure/reflection UI remains in Story 6203; real provider
selection and benchmark enablement remain in Story 6204/MB-369.

## MB-369 delivery boundary

MB-369 adds Consultation's minimal authoritative current-entitlement lookup,
Journal/AI's workload/package router, Gemini/OpenAI structured-output adapters,
versioned exact-revision prompts, additive provenance, and a synthetic
benchmark harness that records normalized quality/safety, latency, token,
cost, malformed-output, and failure evidence. Adapter availability does not
approve a model: real execution remains disabled until the exact route carries
an accepted benchmark approval identifier and credentials. This Story does
not add billing/payment/credit lifecycle, AI Chat or its quota ledger, vector
retrieval/RAG, or PhoBERT.

The implementation and deferred live-provider approval evidence are recorded
in [MB-369 model routing and benchmark foundation evidence](../story-mb-369-model-routing-evidence.md).
The live harness has been exercised, but the full candidate gate remains
deferred after Gemini daily free-tier exhaustion; runtime remains
`DETERMINISTIC_FAKE`.

## MB-568 delivery boundary

MB-568 adds Amazon Bedrock Runtime `Converse` over HTTPS bearer authentication
to the existing shared exact-revision, longitudinal, Support Guide phrasing,
benchmark, and explicit AI Companion provider paths. It does not change the
canonical Zod output contracts, retry policy, routing authority, or no-fallback
invariant. Migration `011_bedrock_provider.cjs` adds `BEDROCK` to persisted
provenance validators and raises the benchmark candidate bound from two to
three while retaining historical provider values.

The adapter removes only Bedrock-unsupported JSON Schema keywords from a deep
copy before transport; normalized outputs still pass the canonical runtime
validators before persistence. Configuration requires a region, a long-term
Bedrock API key in `AWS_BEARER_TOKEN_BEDROCK`, a pinned model, and explicit cost
inputs. IAM/SigV4 is deferred. A real paid validation run remains blocked until
the AWS account has model access and quota, so Bedrock must not be approved for
production routing solely because the adapter exists.

Bedrock structured-output schemas are compiled deliberately before a
controlled traffic window with `npm run bedrock:warm-structured-outputs`. The
paid command covers all four workload schemas for every distinct configured
Bedrock route model and has its own bounded compile timeout; it does not widen
the ordinary Gemini, OpenAI, or Bedrock request timeout. Operators rerun it
after model/schema changes and before traffic when the provider's 24-hour
schema cache may be cold.

## Spoken friend persona (MB-791 F1)

MB-791 F1 adds a separate default-OFF spoken friend-persona flag. It selects a
compact Voice prompt and route prompt version, retaining current-call/explicit
Text-handoff context and existing consent/quota/safety. Exact runtime input
counting applies before friend Voice inference even outside a pilot; the full
JSON output keeps the existing pilot 300/approved 600 and non-pilot 2,000 ceilings.
No Voice suggestions, catalogue, provider switch, storage or API change is added.
Source/fixture checks do not establish real-model tone quality; activation needs
an approved live listening/evaluation window. Details are in
[ADR 0049](../adr/0049-ai-companion-friend-voice-and-suggestions.md).

MB-846d (owner decision 2026-11-23: enabled by default; rollback = revert)
removes the Voice flags: Voice always uses the Mầm prompt
`companion-voice-friend-v3` (tớ, mirrored user address, clean Gen Z words and
banned stock lines as in Text v3, asks what happened on a vague opener without
making the user classify the feeling, at most one question per reply, comfort then
one or two concrete steps), selected Text handoff is always available, and speech
units stream whenever the approved Voice Bedrock route is configured. A spoken
reply is at most 800 characters; a pilot output cap defaults to 600 tokens.
Journal exact-revision and longitudinal analysis always run; the
`JOURNAL_AI_ANALYSIS_ENABLED` toggle is removed (poll interval and lease stay
configurable). Production now runs both workers in every instance; each polls
Mongo every 2,000 ms by default for retries and expired leases (requests
dispatch immediately), and provider spend follows consented user requests with
no extra analysis cap. Voice counts input tokens before every turn and drops the
oldest history pair before refusing; Journal and Agent deploy together. See the
[ADR 0049 MB-846d amendment](../adr/0049-ai-companion-friend-voice-and-suggestions.md).

## Companion conversation eval (MB-845)

The TEXT companion eval replays synthetic CC0 dataset v2 (core, crisis,
hard-negative, suggestion and multi-turn venting scenarios) on the real route
under owner-approved request and USD caps. It reports per-check pass rates,
latency p50/p95 against the 10 s target, tokens, estimated cost, errors and
run-to-run consistency, plus two labelled views with confusion matrix,
precision, recall and F1: the crisis pointer (reply sends the user to Cần trợ
giúp ngay and sets no suggestion) and resource suggestion, with destination
accuracy. Deterministic follow-up-arc checks gate the caring-question arc; a
same-model LLM judge scores it but never gates. The metric measures reply
behaviour only; MB-845 adds no runtime crisis classifier and AI still decides
nothing about safety (MB-846 below adds a lexical crisis-cue heuristic that only
selects the fixed crisis wording). Method, thresholds and before/after results:
[MB-845 evidence](../story-mb-845-companion-eval.md).

## Mầm TEXT response mode (MB-846)

Owner decision 2026-11-23: enabled by default; rollback = revert: Mầm TEXT v3 selects a server directive for every TEXT
turn from the current message and consent-filtered recent conversation history:
LISTEN, CLARIFY, SUPPORT_AND_WRAP_UP, BOUNDARY or SAFETY. This is a bounded
conversation-structure heuristic, not a Care safety determination. The
existing provider crisis instruction and fixed crisis example remain in place
for cues the heuristic misses; the real-provider crisis pointer gate checks
the replies. The mode is neither persisted nor exposed in the public API.
Since MB-846b, Mầm asks no follow-up question by default (only `CLARIFY`
asks one), reply length varies under a 1,500-character limit for every
package, and the send response `assistant` field allows up to 1,500
characters.
With effective L2, MB-846c adds up to three encrypted memory notes on the
owner's other recent Mầm conversations to the provider request; without L2 it
sends none and purges stored notes. See the ADR 0021 and ADR 0050 MB-846c
amendments.
Voice, the suggestion schema and consent boundaries remain
unchanged. See the [ADR 0049 MB-846 amendment](../adr/0049-ai-companion-friend-voice-and-suggestions.md)
and [MB-846 evaluation](../story-mb-846-companion-eval.md).

## Story 6201 authoring decision

Journal authoring remains bounded plain text. The approved mood vocabulary is
`GREAT`, `GOOD`, `OKAY`, `LOW`, and `VERY_LOW`; it records the user's selected
reflection and is not a score, diagnosis, or inferred sentiment. The frontend
owns localized labels and emoji. Journal/AI encrypts mood independently inside
each revision, returns `null` for legacy revisions, and preserves the current
mood when a compatible older client omits it during revise.

Saving is explicit and successful create/revise calls produce one durable
revision. There is no server autosave and no browser-persisted raw journal
draft. The frontend retains a draft in memory after validation, dependency, or
revision-conflict failures and warns before closing the editor or navigating
away with unsaved changes. Prompt selection is presentation-only and is not
persisted.

## Mầm companion state (ADR 0053)

[ADR 0053](../adr/0053-mam-companion-state-and-daily-decisions.md) adds the
owner-scoped `companion-state` module (`src/companion-state/`). One encrypted
`companion_states` document per owner holds the 14-day focus, the 12 most
recent chặng answers (goal, rating, obstacle, connected, `changes`, WHO-5),
the 30 most recent commitments (at most three OPEN) and
the client guide/seen-moment UI state. `GET`/`PATCH /api/v1/companion-state`
read and merge it; `POST /api/v1/companion-state/commitments` and
`PATCH /api/v1/companion-state/commitments/{commitmentId}` create and resolve
commitments with the ProblemDetails codes `COMMITMENT_LIMIT` and
`COMMITMENT_RESOLVED`. Writes use an optimistic revision with one retry, then
409 `CONFLICT`. The state carries enums, dates and UI keys only; no provider
reads it, so it needs no AI consent. Migration `026_companion_states.cjs` must
run before this backend deploys. There is no account-erasure consumer yet
(same named follow-up as companion conversations).
