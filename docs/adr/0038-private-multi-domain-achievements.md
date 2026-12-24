# ADR 0038: Private multi-domain achievements

- Status: Accepted for MB-661 implementation
- Date: 2026-10-13
- Decision ID: `MB-PRIVATE-ACHIEVEMENT-001`
- Owner: Content/Notification, with Journal/AI source ownership
- Policy: [Private achievement policy v1](../policies/private-achievement-policy-v1.md)

## Context

MentalBridge needs an optional private collection that recognizes factual first
steps and bounded participation without converting sensitive activity into a
clinical score, public comparison, or pressure to maintain a streak. Journal,
emotion check-in, and reviewed Resource facts have different owners and deletion
rules. SupportPlan v3 journey events are not yet available for this consumer.

## Decision

Content/Notification owns the collection contract and the frozen
`achievement-rules-v1` taxonomy. The read model is deterministic: reviewed
Resource completion and verified practice come from Content tables; Journal/AI
returns only owner-bound counts, longest streaks, and the exact instants when
the supported three- and seven-day streak thresholds were first reached. No raw
Journal text, emotion/note value, influence factor, PHQ/GAD answer or score,
consultation content, or AI inference crosses the boundary.

Every item is `EARNED`, `UNEARNED`, `SOURCE_UNAVAILABLE`, or `DEFERRED`.
Dependency failure and owner/timezone mismatch fail the affected Journal and
emotion domains closed without erasing available Resource truth. Earned facts
retain their source unlock instant while valid. Authorized source deletion or
correction is reflected on the next deterministic read; there is no duplicate
award ledger to drift from the owner record.

The collection is private to the authenticated owner and visible by default.
Only its reversible `VISIBLE` or `HIDDEN` preference is persisted with optimistic
concurrency. Hiding does not alter or gate any source activity, SupportPlan,
safety, clinical, or professional capability.

`journey.new-chapter` remains `DEFERRED`. It can become eligible only after a
future contract consumes an explicit owner confirmation from appropriate
SupportPlan v3 events. Absence, inactivity, resumed use, or inferred recovery
can never unlock it.

Amendment 2026-11-14: the taxonomy gains the additive Companion domain with
`companion.first-message`. Journal/AI returns, only when Content asks with
`include=companion`, the instant of the owner's earliest retained AI Companion
text message; no chat content crosses the boundary. A missing companion fact or
a Journal/AI failure fails only the affected domains closed. The rule version
stays `achievement-rules-v1` because no existing rule changed.

## Consequences

- Same-day Journal edits and emotion revisions remain one owner day.
- Resource variety counts distinct reviewed resources; practice windows count
  distinct verified days and are never described as a streak.
- Web and future mobile consumers render server status/progress directly and do
  not recompute eligibility.
- Native implementation and evidence remain owned by MB-665 and MB-666.

## Amendment 2026-12-05: factual garden milestones

Owner-approved garden expansion adds nine definitions without changing any prior
definition, threshold, status or source unlock instant. The additive taxonomy
remains `achievement-rules-v1`, following the Companion amendment.

| Definition                                            | Requirement                                            | Evidence                                 |
| ----------------------------------------------------- | ------------------------------------------------------ | ---------------------------------------- |
| `journal.days-3`, `journal.days-7`, `journal.days-14` | 3, 7, 14 distinct retained Journal local days          | `OWNER_SOURCE_FACT`, `DISTINCT_DAY`      |
| `emotion.days-3`, `emotion.days-7`, `emotion.days-14` | 3, 7, 14 distinct retained emotion check-in local days | `OWNER_SOURCE_FACT`, `DISTINCT_DAY`      |
| `resource.variety-5`, `resource.variety-7`            | 5, 7 distinct completed reviewed Resources             | `OWNER_SOURCE_FACT`, `DISTINCT_RESOURCE` |
| `resource.practice-14-days`                           | 14 distinct verified practice days                     | `OWNER_PRACTICE_WINDOW`, `PRACTICE_DAY`  |

These windows never require consecutive days. Journal/AI emits only aggregate
`distinctDayMilestones` when the internal caller opts in with `garden=true`.
Each reachedAt is the earliest instant at which the Nth distinct surviving day
was recorded, after same-day deduplication; unavailable evidence fails only the
new rules closed. Existing streak rules retain their original semantics.
Source correction/deletion remains authoritative on the next read. No award
ledger, raw health content, entitlement effect or persistence migration is added.

The collection has 20 currently eligible definitions and one deferred Journey
definition. Four sanctuary objects always exist; each eligible definition maps
to one of 20 garden rewards. No unique creature depends on `journey.new-chapter`.
Replay is presentation only and never awards an achievement. Consumers accept
12–21 items during rollout; deploy the opt-in provider before the new caller.

Public callers opt in with `GET /api/v1/achievements?garden=true`. Without that parameter the prior 11-definition catalog and its progress units are unchanged, so legacy/mobile consumers never receive DISTINCT_DAY without adopting the garden contract. Web forwards this explicit opt-in through its BFF.
