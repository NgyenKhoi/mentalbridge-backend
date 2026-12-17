# Domain and Use Cases

> Current product authority/navigation: [Current Product Blueprint](CURRENT_PRODUCT_BLUEPRINT.md).
> The integrated description below must follow the latest accepted scope ADR
> chain, currently ADR 0017 plus ADR 0022 and ADR 0034 for SupportPlan v3.

## 1. Product boundary

MB-755 adds the accepted prospective
[AI Voice Companion use case](adr/0046-ai-voice-companion-contract.md): an
authenticated PLUS/PREMIUM USER explicitly grants Care-owned voice consent in
addition to current AI-processing consent, requests a bounded voice session,
speaks to the isolated agent and may stop or withdraw consent. Journal/AI
authorizes admission, every inference turn and reconnect; it owns independent
voice usage and purges current-call RAM context on termination. Voice never
reads saved Journal/text history, books a specialist, mutates a SupportPlan or
spends text answers/Consultation credits. The
[policy](policies/companion-voice-policy-v1.md), planned contracts and
[acceptance evidence](story-mb-755-ai-voice-contract-evidence.md) precede runtime
delivery in MB-756 onward; FREE and existing text users keep current behavior.

MentalBridge provides self-screening, emotional self-tracking, educational support, referral assistance, and follow-up. It does not diagnose, prescribe, provide psychotherapy, dispatch emergency responders, or guarantee continuous human monitoring.

V1 supports exactly two screening and post-screening support domains for the primary Capstone cohort of adults aged 18 through 30 residing in Vietnam: `DEPRESSIVE_SYMPTOMS` through PHQ-9 and `ANXIETY_SYMPTOMS` through GAD-7, focused on generalized anxiety symptoms. It does not claim specialized screening for OCD, trauma/PTSD, panic disorder, social anxiety, bipolar/mania, psychosis, eating disorders, substance use, ADHD, insomnia as an independent domain, personality disorders, or another unapproved concern. An additional domain requires a separately governed product vertical.

ADR 0017 defines the base product-wide scope v2 package, Support Guide,
SupportPlan, reminder, appointment, financial, AI, and safety amendments. ADR
0022 prospectively amends consultation-credit quantities/reservation capacity,
clarifies persisted Support Guide semantics, and requires explicit user-authored
self-report as the fourth reassessment dimension. The two-domain screening
boundary remains unchanged.

The product has four actors:

| Actor      | Goal                                             | Important constraint                                       |
| ---------- | ------------------------------------------------ | ---------------------------------------------------------- |
| Guest      | Complete a PHQ-9/GAD-7 screening privately       | No account history; collect only what is required          |
| User       | Track wellbeing and obtain appropriate support   | Owns and controls access to sensitive data                 |
| Specialist | Manage availability and support consenting users | Sees only scopes granted by the user and required for care |
| Admin      | Operate and govern the platform                  | Does not receive unrestricted journal access by default    |

System actors include configured AI providers, the notification provider, object storage, scheduler, and audit pipeline. A PhoBERT worker is an optional future benchmark actor under ADR 0011, not a current runtime dependency.

## 2. Ubiquitous language

- **Assessment**: one completed PHQ-9 or GAD-7 questionnaire and its immutable scored result.
- **Screening domain**: the bounded symptom concern measured by an approved instrument; V1 has `DEPRESSIVE_SYMPTOMS` and `ANXIETY_SYMPTOMS` only.
- **Screening level**: the band derived only from one published questionnaire's scoring policy; it is not a global mental-health severity.
- **Safety signal**: either a positive deterministic PHQ-9 item-9 result or the user's explicit “Tôi cần hỗ trợ ngay” action, stored independently from questionnaire bands.
- **Support tier**: approved platform support pathway derived from eligible inputs; it is not a suicide-risk label.
- **Support evaluation**: an immutable, versioned Care decision that retains instrument-specific evidence, contributing domains, independent safety evidence, pathway and reason codes.
- **Support Guide**: a persisted immutable one-time Care-approved post-screening guidance snapshot available to every package. “One-time” means one result for one screening context; it is not ephemeral and has no plan lifecycle, schedule, or activity tracking.
- **SupportPlan**: durable Care-owned support data for `PLUS`/`PREMIUM`, with one official current plan, explicit lifecycle, typed actions, and occurrence history; it is not a treatment plan.
- **PlanFocus**: a versioned, plain-language area the user chooses to work on and why it matters; it is not a diagnosis, score, or clinical outcome.
- **PlanAction**: a typed intention within one PlanFocus, with bounded presentation/provenance and an optional owner-domain source reference; it is not a Resource subtype.
- **ActionSchedule**: an optional timezone-aware future-opportunity or reminder rule for one PlanAction; schedule changes do not rewrite prior occurrences.
- **ActionOccurrence**: one dated action instance with open/cancelled state or immutable completion/skip evidence; past-due open items are displayed as overdue rather than silently failed.
- **PlanChangeRequest**: a pending specialist resource proposal governed by Care revalidation and explicit user confirmation; it is not a second SupportPlan.
- **Journal entry**: user-authored private text. It is not a clinical record.
- **Analysis**: structured AI output tied to exact journal source revision(s), bounded period where applicable, prompt version, provider, and model.
- **Reassessment Summary**: Care-owned presentation of four separate dimensions—Screening change, Journal context, Plan engagement, and explicit Self-reported experience—without a combined improvement score. Activity helpfulness/reflection may support the fourth dimension but cannot replace the explicit reassessment self-report.
- **Screening Episode**: Care-owned persisted grouping for the exact PHQ-9 and GAD-7 submitted in one guided `INITIAL_CHECK` or `REASSESSMENT`. It is the resume context across sessions and the provenance boundary for downstream SupportEvaluation; standalone screening history is never inferred into it.
- **Consent grant**: explicit, scoped, revocable permission from one user to one specialist.
- **Referral**: recommendation to seek human support and its operational status.
- **Subscription period**: one paid, time-bounded activation of an immutable plan version.
- **Consultation credit**: one indivisible right to one standard specialist appointment; booking reserves it and evidence-backed completion consumes it.
- **Active appointment reservation**: a `REQUESTED`, `CONFIRMED`, or `IN_PROGRESS` appointment (or exact equivalent reserving state) that counts against package reservation capacity. `SESSION_ENDED` and terminal/non-reserving states do not count.
- **Appointment**: the authoritative scheduled consultation unit linking one user, specialist, slot, credit, channel-eligibility window, completion, review, and earning.
- **AgreedNextSteps**: specialist-authored post-session actions visible to the user; they do not mutate the SupportPlan.
- **Wellbeing digest**: the default at-most-once-daily reminder combining eligible unfinished resources, Journal, and emotion check-in prompts.
- **Follow-up plan**: reminders and check-ins after an intervention/referral/appointment.

Do not use "diagnosis", "patient", "treatment", or "clinical conclusion" in API/domain names unless future licensed clinical governance explicitly changes the product boundary.

## 3. Critical business rules

### Assessment scoring

1. Store the questionnaire definition/version used for every submission.
2. Each answer is an integer from 0 through 3. PHQ-9 has nine answers and GAD-7 has seven.
3. Compute scores on the server; never accept a client-computed score.
4. A submitted assessment is immutable. Correction means voiding it and creating a new attempt.
5. PHQ-9 item 9 uses the versioned deterministic rule in `MB-SAFETY-PHQ9-001`; a positive item remains independent of total-score severity and never relies on an LLM.
6. Anonymous results expire and cannot be silently attached to a registered account. An explicit one-time claim flow may be designed later.
7. Every result retains questionnaire, scoring, and safety-policy versions. Exact approved policy text lives in `docs/policies/`.

### Safety status and support tier

Care calculates questionnaire safety status synchronously from the approved
questionnaire-specific rule and also owns the explicit “Tôi cần hỗ trợ ngay”
action. Either positive PHQ-9 item 9 or that explicit action activates the
safety flow; a `High` or `Severe` band alone does not. Story 1103 publishes
`mb-support-routing-capstone-v1` for bounded authenticated controlled-Capstone
routing from one explicit compatible PHQ-9/GAD-7 pair. AI is not an input to
this routing version and can never define or override standardized scoring or
safety.

Controlled-Capstone routing inputs:

- complete immutable PHQ-9 or GAD-7 results from published versions, explicitly selected in the same user-initiated evaluation;
- the independent PHQ-9 item-9 safety status where applicable.

Each input keeps its own instrument, domain and screening level. Equal PHQ-9 and GAD-7 bands do not mean the same support need, and the product never creates a combined score or global mental-health severity. Safety is a cross-cutting layer: it can prioritize reviewed guidance and professional/immediate-help paths, but it never changes either instrument's score or band.

Unpublished GAD-7 is not an eligible input. A future policy may add automatic latest-result windows, journal indicators or trends only after it versions freshness, consent, confidence, missing-data and conflict behavior.

Independent outputs:

- `NEGATIVE_SAFETY_SCREEN` or `POSITIVE_SAFETY_SCREEN` for the PHQ-9 item-9 rule;
- a support tier of `SELF_GUIDED_SUPPORT`, `PROFESSIONAL_SUPPORT_RECOMMENDED`, or `SAFETY_FOLLOW_UP_RECOMMENDED`;
- reason codes, input references, policy version, and calculation time;
- contributing screening domains and exact instrument-specific evidence.

Rules:

- no explicitly selected eligible result produces `INSUFFICIENT_DATA`, not fabricated certainty; a future time-window policy must treat stale inputs the same way;
- safety status cannot be downgraded by positive AI sentiment;
- changing a policy does not rewrite prior results; reclassification creates a new record;
- the current `mb-support-routing-capstone-v1` tier is historical coarse routing and is not sufficient by itself to select resources or a SupportPlan;
- future plan creation starts from a domain-aware SupportEvaluation and a system proposal; the user cannot submit an arbitrary initial resource list;
- Care revalidates exact versioned eligibility before explicit activation, and a new evaluation never silently changes an existing plan;
- user-facing wording always includes the non-diagnostic disclaimer.

When safety guidance includes a facility directory, the user manually enters
or selects province, district, or another supported area. Every presented entry
has source/provenance, `reviewedAt`, `verifiedAt`, address, phone, coverage, and
active status. Without coordinates and a distance calculation, copy says “cơ
sở trong khu vực đã chọn”, never “gần nhất”. MentalBridge does not
automatically call, share location, email a safety alert, notify a third party,
auto-book a specialist, or claim guaranteed response.

### Reassessment and longitudinal context

Reassessment never asks one signal to decide whether the user “improved.” Care
presents four separate dimensions:

1. **Screening change**: deterministic, versioned PHQ-9/GAD-7 score and band comparison, kept instrument-specific;
2. **Journal context**: AI-derived contextual/emotional evidence limited to consented journal entries in bounded periods, with explicit coverage;
3. **Plan engagement**: factual SupportPlan occurrence evidence such as completion/skip and coded barriers;
4. **Self-reported experience**: an explicit reassessment input authored by the user about how the period has been going.

Activity helpfulness and bounded occurrence reflection may support dimension 4
when reuse is approved, but they do not substitute for the explicit
reassessment self-report. AI or Care must not infer the user's self-report from
Journal context or occurrence behavior alone.

MB-808 adds an optional closed-catalog symptom checklist to that explicit
source under the dated [policy v2 amendment](policies/support-plan-policy-v2.md#mb-808-reassessment-checklist-amendment--2026-11-06).
It carries no score and an empty checklist proves no absence. Immutable
snapshots preserve codes and catalog/map provenance; only native-v3 review can
offer exact Content-admitted resource alternatives inside existing slots,
followed by the user's existing two confirmations. Historical JSON and legacy
plans are never hydrated or converted to obtain these options.

The first dimension is the standardized symptom-measure comparison. The second
is non-standardized, model-derived, context-dependent evidence and must expose
data coverage. Sparse or imbalanced journal periods produce
`INSUFFICIENT_DATA`; absence of a journal mention never proves that a difficulty
resolved. The dimensions may contradict one another and cannot be collapsed
into a recovery percentage, clinical improvement verdict, adherence score, or
global score.

For MB-371, each comparison period is a half-open 7-31 day range and the two
ranges are equal in duration and non-overlapping. Journal/AI selects exact
current owned revisions by `occurredAt`, supports explicit exclusions, and
caps selection at 50 entries per period. Directional comparison requires at
least three entries in each period and no greater than a 2:1 count imbalance.
Care consumes only the minimized exact-source evidence under current
effective L2 `AI_CONTEXT_PROCESSING` consent under [ADR 0050](adr/0050-two-level-ai-consent.md).

MB-386 implements the first Care composition baseline as an immutable owner
snapshot. MB-559 adds a versioned explicit current-period self-report and
canonical v2 composition while keeping historical v1 snapshots readable. The
selected current PHQ-9/GAD-7 results are compared locally with their immediately
preceding compatible results. Journal/AI evidence must match the requested
periods and degrades to an explicit `UNAVAILABLE` state without hiding local
dimensions. Activity helpfulness/reflection remains separately labelled
supporting evidence rather than the fourth dimension itself.

Reassessment never mutates a SupportPlan. Care freshly revalidates the current
plan and alternatives. If the current plan remains valid, the user may continue
or keep it according to the available alternatives. If the current plan is no
longer admissible, it is not offered as a normal keep choice. Replacement uses
the governed atomic `SUPERSEDE`/`ACTIVATE` flow and explicit user confirmation.

AI may surface contextual signals, recurring themes, preferences, barriers, and
helpful patterns for a SupportPlan review. Care remains responsible for finding
allowed alternatives, and the user reviews and confirms any change.

### SupportPlan actions and source authority

The canonical aggregate is `SupportPlan -> PlanFocus -> PlanAction ->
ActionSchedule -> ActionOccurrence`. Allowed action types are `RESOURCE`,
`JOURNAL`, `EMOTION_CHECK_IN`, `ROUTINE_SELF_MANAGEMENT`,
`PROFESSIONAL_SUPPORT`, `REASSESSMENT_SCREENING`, and `SELF_REPORT_REVIEW`.
Care owns plan orchestration; Content, Journal/AI, Consultation, and Care
screening retain their source facts and authorization.

Care accepts only known action-type/source-owner pairs and bounded well-formed
references. External completion must be an owner-authorized minimized fact for
the same user and compatible action. A browser ID, route visit, reminder
dismissal, draft content, or AI inference is not authoritative evidence.
`RESOURCE` retains its exact ResourceVersion and publication eligibility.

Occurrence generation is capability-based for every schedulable action rather
than Resource-specific. Editing future schedule behavior does not rewrite prior
occurrences. Skipping records only that occurrence choice and never changes an
appointment, entry, check-in, assessment, or the overall plan outcome.

Care never copies raw Journal text, emotion values/notes, assessment answers or
raw scores, consultation notes/messages, or another owner's payload into a
plan. Existing v2 resource plans remain supported and are exposed to v3 only
through a read projection marked `V2_RESOURCE_ADAPTER`; no v2 history is
backfilled or silently dual-written.

### Consent and access

1. General privacy acceptance, L1 AI trò chuyện (`AI_PROCESSING` v2), dependent L2 AI dùng bối cảnh (`AI_CONTEXT_PROCESSING` v1), separate Voice v3 (ADR 0048 fixui-1218 amendment), research-data consent, and specialist access are separate decisions. Existing current AI v2 grants remain L1-only; L2 is never backfilled. Withdrawal suspends dependent L2 without rewriting its decision; explicit L1 regrant restores a current true L2. See [ADR 0050](adr/0050-two-level-ai-consent.md).
2. Specialist grants are scoped: `ASSESSMENTS`, `RISK_SUMMARY`, `EMOTION_TRENDS`, `JOURNAL_ENTRIES`.
3. Journal access should support selected-entry scope; "all past and future journals" must never be the quiet default.
4. Revocation blocks new reads immediately but does not falsify historical audit records.
5. Every specialist read of sensitive user data writes an audit event with actor, subject, scope, purpose, and correlation ID.
6. Admin operational access excludes raw journal content unless a separately authorized moderation/safety workflow requires it.

### Subscription, upgrade, and credits

For new target periods governed by `consultation-credit-v2`:

| Package   |        V2 price/paid period | Consultation credits | Max active reservations | Main access |
| --------- | --------------------------: | -------------------: | ----------------------: | ----------- |
| `FREE`    |                       VND 0 |                    0 |                       0 | Standard persisted Support Guide, Journal, emotion check-in, reviewed resources, default five delivered AI responses/day, specialist browse only |
| `PLUS`    | VND 5,000 test fixture |                    4 |                       2 | Higher AI quota, persistent SupportPlan/lifecycle tracking, four credits per paid period |
| `PREMIUM` | VND 10,000 test fixture |                   10 |                       4 | No displayed daily AI-response limit, server fair-use/token/rate limits, optional stronger model, advanced recommendations, ten credits per paid period |

- `FREE` is the default. Scoring, disclaimer, safety flow, Support Guide,
  reviewed safety guidance, reviewed-resource count, specialist browse, and
  access to owned data are never paywalled. `FREE` cannot book a consultation.
- Historical `consultation-credit-v1` periods remain `0/1/3` under their exact
  policy/version and are never rewritten to `0/4/10`.
- Successful paid-package purchase or period provisioning grants credits
  exactly once. Unused credits expire at period end and do not roll over.
- Credit balance and reservation capacity are separate server-authoritative
  checks. `PLUS` may hold at most two active appointment reservations and
  `PREMIUM` at most four.
- `REQUESTED`, `CONFIRMED`, and `IN_PROGRESS` count toward reservation capacity.
  `SESSION_ENDED` and terminal/non-reserving states do not.
- Reschedule-as-new replaces one logical reservation and must not be rejected
  merely because the reservation being replaced currently occupies the user's
  own cap.
- `FREE` to a paid package is a purchase. `PLUS` to `PREMIUM` is the only
  upgrade. Downgrade and user-initiated refund APIs are unsupported.
- Each credit snapshots a fixed VND `creditAllocation`; a completed appointment
  creates a 70% specialist share of that allocation. It is never 70% of the
  entire package price. The prospective [MB-812 staging exception](adr/0032-payment-and-specialist-payout-baseline.md#mb-812-funded-staging-demo-amendment-2026-11-04)
  derives only new verified-funded demo earning allocations from collected
  price divided by frozen plan credits, rounding both stages down to whole VND.
- The production-planned prices are 1,390,000 VND for `PLUS` and 3,490,000 VND
  for `PREMIUM`; both allocate 300,000 VND per consumed credit and therefore
  create a 210,000 VND specialist earning. Planned values are documentation and
  design only; runtime continues to use the explicit 5,000/10,000 VND fixtures.
- [ADR 0047](adr/0047-payos-active-gateway-momo-dormant.md) permits PayOS collect
  on staging only using the unchanged 5,000/10,000 VND test catalogue and
  full-price/zero-offset upgrade policy. MoMo remains dormant. Production and
  real payout require separate approval; fixture/legacy synthetic earnings stay
  non-redeemable. MB-812 permits only new exact verified-funded demo snapshots
  through explicitly gated staging PAYOS, with configured minimum/hold and no
  production or historical changes.
  Settlement requires fully matched verified webhook or authenticated PayOS
  reconciliation through the same atomic path.
- Resources have no package-specific count limit. AI token/request quota,
  capability entitlement, credits, and reservation capacity are the commercial controls.

### Appointments and bounded consultation

Appointment transitions:

```text
REQUESTED -> CONFIRMED | REJECTED | EXPIRED | CANCELLED
CONFIRMED -> IN_PROGRESS | SESSION_ENDED | CANCELLED
IN_PROGRESS -> SESSION_ENDED
SESSION_ENDED -> COMPLETED only after the applicable evidence policy passes
```

The existing runtime stores no-show/insufficient-evidence/review in
`sessionOutcome`, not appointment status. Disputes are a separate bounded
OPEN/RESOLVED workflow. See the single versioned
[state/settlement map](policies/consultation-journey-state-map-v1.md)
(`consultation-journey-v1`, MB-623) for exact credit and earning effects.

- V2 modes are only `IN_APP_CHAT` and `IN_APP_VIDEO`; new `IN_PERSON`, phone,
  and external meeting-link appointments are disabled. Historical in-person
  appointments remain readable under their snapshotted v1 policy.
- A slot can belong to at most one active appointment and a credit to at most one active appointment; enforce both transactionally.
- Every slot is 60 minutes. A specialist publishes discrete bookable slots from their working schedule in an IANA timezone; the server stores UTC. The user chooses one slot and booking snapshots its start, end, timezone, and mode on the appointment.
- A request may target an unexpired slot without an advance-booking delay, including an active window. Booking requires an available credit, reservation capacity under the current package, and a still-selectable slot; it atomically holds one credit and slot and does not consume the credit. The assigned Specialist must explicitly accept before interactive access.
- The specialist responds by `min(requestedAt + 24h, startsAt - 2h)`, otherwise the request expires and both holds release.
- The owner-approved local/dev DEMO video exception in [ADR 0039](adr/0039-livekit-cloud-video-consultation.md#approved-local-demo-amendment-2026-10-14) is opt-in and defaults disabled. It allows both assigned actors to join a qualifying DEMO appointment immediately after explicit Specialist acceptance, even before its scheduled start. Booking/discovery/deadline rules remain the current public contract. Booked snapshots/end cutoff and completion/credit/earning invariants do not change; early demo transport remains unverified with credit HELD. PAID/FREE, chat, staging and production keep the scheduled connection rule.
- Eligible cancellation, rejection, expiry, specialist suspension before start, specialist/system cancellation, or specialist no-show releases the appointment credit. User cancellation inside 24 hours of a confirmed start or user no-show forfeits it under the applicable versioned policy. Only evidence-backed completion consumes it and creates one earning; this is a credit outcome, never a cash refund.
- Rescheduling preserves old history and creates a linked new request. It never mutates the old slot snapshot and must handle the concurrent-reservation cap as one logical replacement.
- Participants may enter waiting ten minutes before start. At `endsAt`, the
  appointment becomes `SESSION_ENDED` and chat/video interaction closes.
  Elapsed time never creates `COMPLETED`. Completion requires accepted
  server-observed chat evidence or server/provider-observed video evidence; an
  unresolved issue may enter an approved dispute/review outcome.
- A specialist cannot finalize a session or consume a credit unilaterally. Direct or 24/7 friend-style specialist messaging is not a consultation path.
- Deleting a message is a tombstone operation; moderation/audit retention follows policy.
- Only a user from a completed appointment may create one review for that appointment.
- Continuity uses repeated appointments, a user-reviewed pre-session
  `ConsultationBrief`, and post-session `SessionSummary` plus
  `AgreedNextSteps`. Reuse requires user approval. A specialist-proposed exact
  resource becomes a Care-owned `PlanChangeRequest`; Care revalidates
  eligibility/current plan state and the user confirms it. Appointment
  existence never grants raw journal, raw answer, full AI-history, ongoing
  specialist access, or authority to create another SupportPlan.

### Deletion and retention

- Account deletion is an asynchronous, idempotent workflow across services.
- Legal/security audit entries may be retained but must minimize or pseudonymize subject data.
- Backups expire according to retention policy; deletion cannot promise immediate removal from immutable backups.
- Research exports must be separately consented, de-identified, and unlinkable to operational account identifiers.

## 4. Use-case catalogue

The project-tracking workbook currently groups the 162 functions into seven delivery use cases. The detailed scenarios below refine those groups; they do not restore the previous thirteen-UC numbering.

### UC-01 Authentication & User Management

**Actors:** Guest, User, Specialist, Admin

**Scope:** registration for users/specialists, login/logout, password recovery, role authorization, profile/privacy, consent, specialist grants, personal-data deletion request, and anonymous assessment entry.

**Main flow:** Identity validates credentials and owns account/session state; Care owns health profile and consent. After specialist registration, Consultation records the profile approval state as pending; this is not an Identity account state and requires no document upload. A guest may start a short-lived anonymous assessment without creating an account.

**Exceptions and acceptance:** duplicate identity, expired/reused challenge, disabled account, excessive attempts, unsupported/expired grant, and deletion restrictions produce stable errors. Consent choices are independent and versioned; revocation blocks new reads. Anonymous data is never silently attached to a later account. Security and sensitive-access actions emit minimized audit facts.

### UC-02 Mental Health Assessment & AI Analysis

**Actors:** Guest, User, Admin, System

**Scope:** journal CRUD, PHQ-9/GAD-7 submission/result/history/deletion, LLM emotion analysis and re-run, benchmark execution/results, screening/safety/support display, and personal emotional analytics.

**Main flow:** Care serves an immutable questionnaire version, validates complete answers, scores deterministically and returns screening guidance synchronously. On an explicit user request for one exact current journal revision, Journal/AI forwards the verified user bearer to check effective L2 `AI_CONTEXT_PROCESSING` before any source content access, creates an idempotent MongoDB job, atomically claims it with a lease, and re-checks consent immediately before each attempt. It also obtains the current server-authoritative package from Consultation and snapshots one versioned `EXACT_REVISION` route before invoking the selected adapter. `FREE`/`PLUS` share the baseline route and `PREMIUM` may use a stronger approved route; retries never change provider/model. The bearer is never persisted. Real Gemini/OpenAI execution remains disabled until its exact provider/model configuration has approved synthetic benchmark evidence; CI uses the deterministic fake and PhoBERT remains deferred.

**Exceptions and acceptance:** incomplete/invalid answers do not persist a final score; duplicate submission/analysis is idempotent; stale questionnaire requires restart; AI/provider failure never makes the journal or assessment unavailable. Consent or entitlement uncertainty fails closed before a provider call. A run has a 30-second timeout per attempt and at most one retry for HTTP 429, provider 5xx, or transport failure, with no automatic cross-provider fallback. Raw journal content, bearer tokens, raw provider output, and chain-of-thought do not enter persistence, events, or logs. AI cannot calculate PHQ/GAD scores, downgrade a safety path, determine entitlement/resource eligibility, provide the user's explicit reassessment self-report, or mutate a SupportPlan. Analytics distinguish missing data from zero and expose source freshness.

### UC-03 Intervention & Support

**Actors:** User, Admin, System

**Scope:** deterministic and explicit-user safety signals, all-tier Support
Guide, domain-aware SupportEvaluation, paid SupportPlan, entitlement-aware
personalized support, reviewed safety guidance and directory, self-help
resources, and governed notification/follow-up triggers.

**Main flow:** Care evaluates versioned local scoring, domain and safety rules
and produces a persisted immutable Support Guide for every package. The Guide
remains owner history but has no lifecycle, schedules, activity occurrences, or
engagement tracking. After a guided initial check or reassessment completes, Care
ensures that Guide for the latest completed episode's exact evaluation and exposes a read-only resume pointer
whose ordered next action is safety support, professional support, the existing
plan or draft, paid plan proposal, then reviewed resources (MB-668). For an entitled `PLUS`/`PREMIUM` user, Care applies the
current SupportPlan selection policy, composes the bounded proposal, and owns
the single official SupportPlan. Native v3 composition groups typed actions
under PlanFocus and attaches optional generic schedules; source domains retain
their facts. The user reviews allowed choices; Care revalidates evaluation,
entitlement, policy, source authority, and exact resource eligibility before
activation or change. Specialist suggestions enter as Care-owned
`PlanChangeRequest`, never a second plan. Content/Notification owns reviewed
localized resources and eligibility metadata. Safety and professional-support
guidance precede ordinary plan controls; an explicitly accepted professional
path may become a `PROFESSIONAL_SUPPORT` action without moving appointment
authority into Care. Once active, Care persists deterministic dated occurrences
for each schedulable action with local time and exact source provenance. The
user may complete only Care-owned/manual action types; linked external actions
are fulfilled by authoritative owner facts. The user may skip an allowed
occurrence and explicitly pause, resume, complete, replace, or discard the
applicable plan state.

**Exceptions and acceptance:** missing/stale support inputs yield stable
fail-closed results and create no plan; AI cannot decide safety. MB-372 reloads
the same persisted current draft without recomputing remote facts; MB-373
implements bounded choices and activation; MB-513 implements Care-owned
schedules/occurrences; MB-374 owns ordinary lifecycle/history; MB-376 owns
occurrence engagement. Retry/reload cannot duplicate a logical occurrence, and
passing its scheduled time produces only the compatible read projection
(`MISSED` in v2, `OVERDUE` in v3) rather than an adherence judgment.
Review/publication alone never makes a resource
plan-eligible, while package entitlement never imposes a resource-count limit.
Unknown action types, malformed source references, external-fact spoofing, and
cross-owner injection fail closed. V2 rows and history remain unchanged; v3
reads mark their virtual resource-action projection `V2_RESOURCE_ADAPTER`.
Immediate guidance is returned before ordinary plan controls and without
waiting for optional dependencies. Area-filtered facility results do not claim
“nearest”; no safety email, automatic call, location sharing, third-party
notification, auto-booking, or guaranteed response occurs.

### UC-04 Specialist Discovery & Appointment

**Actors:** User, Specialist, Admin

**Scope:** specialist discovery/recommendation, service-plan entitlement and consultation credits, specialist profile approval, availability, booking/transitions, earnings, reviews, and related administration. Real plan purchase/upgrade and payout are Consultation/Billing commercial capabilities but remain separately delivery-gated.

**Main flow:** an approved specialist publishes non-overlapping 60-minute
in-app chat or in-app video availability. `FREE` may browse but cannot book. An
entitled paid user with an available credit and remaining reservation capacity
requests a slot; Consultation atomically snapshots interval, timezone, and mode
and holds the slot and credit. `PLUS` target periods provide four credits and a
maximum of two active reservations; `PREMIUM` target periods provide ten and a
maximum of four. At the scheduled end, the server closes the channel and
records `SESSION_ENDED`. Accepted server/provider evidence is still required
for `COMPLETED`; only then does Consultation consume one credit and produce the
completion fact used by settlement to create one earning equal to 70% of its
snapshotted allocation. MB-812's default-off staging-only funded policy derives
that earning allocation from the exact real PayOS receipt per frozen plan
credit, preserving nominal period allocations and baseline production rules.

**Exceptions and acceptance:** concurrent booking or upgrade against scarce
credit/slot/reservation capacity yields one consistent winner; mutations and
provider callbacks are idempotent; request expiry, rejection, cancellation,
replacement-request reschedule, no-show, dispute, and completion apply the
approved credit rule exactly once. Unused period credits do not roll over.
`PLUS` to `PREMIUM` is the only upgrade; downgrade and user refund APIs are
unsupported. No earning is created for timer-only `SESSION_ENDED`, cancellation,
no-show, or unresolved dispute. Appointment existence never grants
health/journal access; sharing requires an approved pre-session brief and grant.

MB-635 extends UC-04 with a private amendment to an approved specialist profile.
The live approved fields stay public and eligible while the specialist saves,
submits, corrects, resubmits or cancels a proposed change. Cancellation is
terminal, keeps the private audit history and allows a new amendment from the
current public snapshot. ADMIN reviews amendments
separately from initial submissions; approval atomically promotes a new immutable
approved content version, while rejection leaves the previous snapshot unchanged.
Suspension still controls operations, and normal amendments never rewrite
appointments, credits or availability. See
[ADR 0033](adr/0033-reviewed-specialist-profile-amendment.md).

### UC-05 Communication & Follow-up

**Actors:** User, Specialist, Admin, System

**Scope:** eligible consultation conversations, realtime
messages/receipts/tombstones/reports, follow-up/check-ins/reassessment,
wellbeing digest, opt-in resource reminders, one-time appointment reminders,
and progress comparison.

**Main flow:** Realtime authorizes an eligible relationship, persists a message
before acknowledgement and uses Redis only for ephemeral fan-out. Care records
milestones/check-ins and repeated assessments. Reassessment combines four
separate dimensions and includes an explicit user-authored Self-reported
experience input; it never computes one recovery verdict. Content/Notification
schedules and persists at most one default wellbeing digest per user/day,
separately opted-in resource reminders, and one dedicated-opt-in appointment
email targeting exactly 60 minutes before start under
`MB-APPOINTMENT-EMAIL-REMINDER-001`. Appointment/version deduplication,
quiet-hour deferral or suppression, lifecycle invalidation, and a strict
before-start cutoff govern its delivery attempts. AI may phrase approved facts
but cannot decide recipient or scheduling.

**Exceptions and acceptance:** reconnect restores missed state through
cursor-based REST history; duplicate `clientMessageId` returns the original
message; Redis/Kafka/provider failure cannot lose durable chat/domain state.
No automatic safety email is created. Reports expose only minimal moderation
context, and follow-up charts avoid diagnostic or causal claims.

### UC-06 Specialist Portal

**Actor:** Specialist

**Scope:** workload/dashboard, appointments and unread chats, consenting-user list/details, scoped assessment/emotion/journal views, earnings, payout history, and pending payout.

**Main flow:** Consultation composes its own workload and authoritative earnings/provider-payout views, and requests the minimum authorized health projection from Care or Journal/AI. The client continuity list is derived only from the currently approved specialist's confirmed, in-flight, or recent appointment relationships; Care adds a display name and current access provenance without turning the view into a user directory.

**Exceptions and acceptance:** each sensitive read checks the current exact grant and fails closed on timeout, suspension, revocation, deletion, schedule drift, or expiry. Journal access is selected-entry/range scoped, not all past/future by default. The continuity list excludes raw journals, answers, AI output, SupportPlan state, private chat, and other-specialist notes. Dashboard projections expose freshness and never become authorization truth. Other services cannot calculate financial balances independently from Consultation/Billing.

### UC-07 Administration

**Actor:** Admin

**Scope:** bounded dashboard; user/specialist administration; subscription/payment/payout monitoring; reviewed resource CRUD; review/chat moderation; appointment monitoring; dataset/evaluation; reporting; audit; and retention.

**Main flow:** each data owner exposes an authorized admin command/query or publishes a minimized projection. Moderation snapshots only necessary evidence; reporting uses versioned projections instead of runtime distributed joins.

MB-586 adds bounded Identity-owned recurring ACCOUNT_ACTIVITY schedules. The
owner-confirmed delivery group/target is ADMIN / ADMIN_REPORT_HISTORY. Scheduled
occurrences enter the same versioned report-job engine as manual requests, with
atomic schedule advancement and unique occurrence identity. ADMIN can pause,
resume, replace, and soft-delete schedules using current revisions. Existing
report history, protected artifact downloads, failure evidence, and idempotent
retry remain authoritative; no raw health content or external delivery is added.

**Exceptions and acceptance:** admin role does not grant unrestricted raw journal/chat/assessment, payout-destination data, or provider payload access. Changes record stable reasons and append-only audit facts. Aggregates enforce cohort/privacy thresholds and projection freshness. Retention changes remain owner-enforced and do not rewrite historical audit evidence. A payout becomes successful only from a verified provider result/status query.

### UC-08 Community peer support

**Actor:** User

**Scope:** pseudonymous personal-story publication, chronological comments and one-level replies, supportive interaction, and governed visibility inside the independent Community context.

**Main flow:** an authenticated user reads active visible posts, publishes under a per-post Community or anonymous identity, optionally marks their post with the bounded non-clinical `SENSITIVE_CONTENT` presentation warning, and may add an idempotent comment or reply to one active top-level comment. The user may browse their own bookmarks newest-saved first, open a still-visible saved post, and remove its bookmark. The author may add or remove the warning with exact-version concurrency; an authorized moderator may do the same through an audited action without changing post lifecycle. The comment author may edit or tombstone their own text with exact-version concurrency; Community updates the active post count and retains immutable local revision history.

**Exceptions and acceptance:** hidden/removed posts and comments plus either direction of a Community block fail closed, including in the private saved collection. Saved membership cannot be selected for another owner and is not used for ranking, profiling, or health inference. Community text is not emitted or reused as Care, Journal/AI, screening, SupportPlan, specialist, or diagnostic evidence. Negative sentiment or distress never automatically adds a warning, removes content, infers diagnosis/severity, books care, or contacts another party. V1 comment ordering is deterministic `(created_at, id)` ascending, saved ordering is deterministic `(bookmark.created_at, post_id)` descending, and reply nesting is limited to one level.

## 5. Suggested MVP and deferrals

### MVP (iterations 1-2)

- user registration/login/reset and basic RBAC;
- versioned PHQ-9/GAD-7, authenticated and anonymous scoring;
- user consent and journal CRUD;
- one asynchronous LLM provider integration with schema validation;
- deterministic instrument-specific screening, cross-cutting safety behavior, and domain-aware system-proposed support;
- basic admin management of reviewed self-help resources;
- audit for security and sensitive-data access.

### Human-support release (iteration 3)

- specialist approval/profile/search without verification-document upload, using the approved non-clinical ranking order;
- `PLUS`/`PREMIUM` VND purchase/upgrade and `consultation-credit-v2` workflow defined by ADR 0022;
- in-app chat/video availability plus race-safe 60-minute appointment booking with reservation-cap enforcement;
- appointment-scoped `ConsultationBrief` consent and specialist view;
- evidence-based consultation completion, user-approved reuse of `SessionSummary`/`AgreedNextSteps`, Care-owned `PlanChangeRequest`, chat, reminders, reviews, and follow-up.

### Research/governance release (iteration 4)

- moderation and account deletion orchestration;
- aggregate reporting and retention configuration;
- isolated provider-neutral benchmark dataset pipeline, with PhoBERT comparison optional after its activation gate passes.

In-app video is the second approved v2 mode but remains unavailable until its
call/signaling/provider/security/evidence contract passes. ADR 0027 formally
adds only the governed Community Contract v1 peer-support context; broader
social networking and mental-health-profiled ranking remain out of scope. New
in-person, phone, external meeting links, room management, organization
tenancy, automatic emergency dispatch, custom model training, automated cash
refunds, and Kubernetes are out of scope unless formally added. Real MoMo
payment/payout remains disabled until explicit production approval, credentials,
retention, and operational reconciliation readiness exist. ADR 0032 fixes the
planned VND design values and the current 0/5,000/10,000 VND integration-test
catalogue without turning either into permission for real-money production.
ADR 0047's explicit staging-only PayOS exception permits the unchanged test
catalogue without production enablement or redeemable fixture earnings.

## 6. Open product decisions

These remain open for the affected production or optional feature. Under ADR 0010 they do not block a base questionnaire that has passed the controlled Capstone publication gate:

SupportPlan template ownership, historical v2 core/optional slots and 1-5
resource bounds, deterministic composition, v3 typed-action taxonomy and
source/evidence authority, safety-positive activation, `PRIMARY`/`ADJUNCT`
eligibility roles, per-user lifecycle invariants, persisted Support Guide
semantics, four-dimension reassessment structure, and the `0/4/10` no-rollover
credit/reservation-cap target are no longer open. They are governed by the
accepted ADR chain and current policies. Runtime/provider delivery gates remain
open where explicitly stated.

1. The current `mb-support-routing-capstone-v1` runtime remains immutable historical coarse routing. Additive `mb-support-routing-capstone-v2` implements explicit domain-bearing evidence and independent item-9 safety under issue #48. Any automatic latest-result freshness window and downstream plan runtime remain separately gated. PHQ-9 item-9 core behavior is executable through `MB-SAFETY-PHQ9-001`.
2. Specialist profile/approval/discovery policy is fixed by ADR 0014 and amended by ADR 0017/0022. Compatible v2 APIs, persistence, seeded-demo data, and frontend implementation remain delivery work.
3. Exact Vietnamese production safety/disclaimer wording, directory source governance, and whether a specific emergency number may appear as versioned safety content. Directory entries must already meet current provenance and verification requirements.
4. Retention duration for user-visible `SessionSummary` and `AgreedNextSteps`; MB-385 fixes amendments as append-only versions, while user approval before reuse and Care ownership of any `PlanChangeRequest` remain fixed.
5. Minimum user age and guardian/consent behavior if expansion includes users under 18.
6. Consent text/versioning, retention periods, deletion SLA, export scope, and applicable Vietnamese regulation review before public real-user data collection. Synthetic controlled demos do not require these values to publish a questionnaire.
7. Chat/video duration and the separation of `SESSION_ENDED` from completion are fixed. Video signaling/provider, presence evidence, recording prohibition, reconnect/failure behavior, and exact completion evidence remain open contract work.
8. Dataset licenses, label mapping, train/test leakage controls, and research ethics approval. PhoBERT additionally requires an approved narrow classification task, deterministic preprocessing, and a compatible versioned fine-tuned checkpoint before implementation.
9. Production provider enablement, credential/key rotation, chargeback reconciliation and financial retention. ADR 0032 fixes planned VND prices/allocation/settlement hold; ADR 0047 fixes staging-only PayOS pay-in and the unchanged test-catalogue exception. Its accepted [2026-11-04 payout amendment](adr/0047-payos-active-gateway-momo-dormant.md#mb-787-payout-amendment-2026-11-04) unblocks separately ready staging bank payout in MB-787, with exact manual ADMIN account confirmation, validated one-item batches, matched authenticated child proof and provider-affine reconciliation. At 24h uncertain funds remain reserved for review; explicit FAILED-only ADMIN retry preserves frozen lineage. [MB-812](adr/0047-payos-active-gateway-momo-dormant.md#mb-812-funded-staging-demo-amendment-2026-11-04) permits only new verified-funded staging demo earnings with explicit config; legacy/FAKE synthetic redemption and production stay blocked. MB-788 owns provider-minimum confirmation and funded live interoperability. Runtime FX, downgrade, user refund and credit rollover remain unsupported.
10. Whether WBS 28-29 are end-user/research benchmark views distinct from admin WBS 155-156, or duplicate functions that should share one admin-only workflow.

The domain correction is recorded in [ADR 0012](adr/0012-two-domain-screening-and-system-proposed-support-plans.md); current cross-feature scope is governed by [ADR 0017](adr/0017-product-scope-v2.md) as amended by [ADR 0022](adr/0022-current-product-blueprint-amendments.md).
