# Private achievement policy v1

| Field            | Value                                                                                      |
| ---------------- | ------------------------------------------------------------------------------------------ |
| Policy version   | `achievement-rules-v1`                                                                     |
| Decision         | [ADR 0038](../adr/0038-private-multi-domain-achievements.md), `MB-PRIVATE-ACHIEVEMENT-001` |
| Collection owner | Content/Notification Service                                                               |
| Source owners    | Journal/AI for Journal, emotion and AI Companion; Content/Notification for Resources       |
| Visibility       | Private owner-only, visible by default, reversibly hideable                                |

## Frozen definitions

| Definition ID               | Domain    | Tier             | Requirement                                                             | Evidence class           |
| --------------------------- | --------- | ---------------- | ----------------------------------------------------------------------- | ------------------------ |
| `journal.first-entry`       | Journal   | `FIRST_STEP`     | First active private Journal entry                                      | `OWNER_SOURCE_FACT`      |
| `journal.streak-3-days`     | Journal   | `STEADY_STEP`    | First factual three-day writing streak                                  | `OWNER_STREAK_MILESTONE` |
| `journal.streak-7-days`     | Journal   | `DEEPENING_STEP` | First factual seven-day writing streak                                  | `OWNER_STREAK_MILESTONE` |
| `emotion.first-check-in`    | Emotion   | `FIRST_STEP`     | First active emotion check-in                                           | `OWNER_SOURCE_FACT`      |
| `emotion.streak-3-days`     | Emotion   | `STEADY_STEP`    | First factual three-day check-in streak                                 | `OWNER_STREAK_MILESTONE` |
| `emotion.streak-7-days`     | Emotion   | `DEEPENING_STEP` | First factual seven-day check-in streak                                 | `OWNER_STREAK_MILESTONE` |
| `resource.first-completion` | Resource  | `FIRST_STEP`     | First completed reviewed Resource                                       | `OWNER_SOURCE_FACT`      |
| `resource.variety-3`        | Resource  | `STEADY_STEP`    | Three distinct completed reviewed Resources                             | `OWNER_SOURCE_FACT`      |
| `resource.practice-3-days`  | Resource  | `STEADY_STEP`    | Verified practice on three distinct local days                          | `OWNER_PRACTICE_WINDOW`  |
| `resource.practice-7-days`  | Resource  | `DEEPENING_STEP` | Verified practice on seven distinct local days                          | `OWNER_PRACTICE_WINDOW`  |
| `companion.first-message`   | Companion | `FIRST_STEP`     | First retained owner text message to the AI Companion                   | `OWNER_SOURCE_FACT`      |
| `journey.new-chapter`       | Journey   | `JOURNEY`        | Future explicit owner confirmation from a suitable SupportPlan v3 event | `USER_CONFIRMED_JOURNEY` |

Streak achievements recognize a historical bounded fact and never require the
current streak to continue. Missing a day cannot revoke, penalize, or reduce
access. Resource practice windows are distinct days and are not streaks.
Verified Resource practice counts with or without a SupportPlan link.

`companion.first-message` was added on 2026-11-14 as an additive definition
under the same `achievement-rules-v1`: no existing definition, threshold,
state, or unlock instant changed, so no award needs `GRANDFATHERED` and the
rule version is unchanged. Its only evidence is the creation instant of the
owner's earliest retained `USER` message in an AI Companion text conversation;
no message content, title, context, or count leaves Journal/AI. Voice-call turns
are not part of this evidence. Because conversations are retained only for the
configured chat retention period and can be deleted by the owner, the fact
follows the source rule below: when no conversation with an owner message
remains, the next read returns `UNEARNED`, and a later message unlocks it again
with that message's instant. An older Journal/AI response without the companion
fact is `SOURCE_UNAVAILABLE`, never `UNEARNED`.

## State, correction, and privacy

`EARNED` requires exact source evidence and includes its first valid unlock
instant. `UNEARNED` includes only bounded factual progress. `GRANDFATHERED`
preserves an award earned under an older frozen rule version after a later rule
version replaces it; version 1 does not currently emit this state.
`SOURCE_UNAVAILABLE`
hides progress and unlock time rather than displaying stale values. `DEFERRED`
has no current eligibility path. Future rule changes require a new rule version;
they do not overwrite this taxonomy.

Active source deletion or correction is authoritative on the next read. A fact
that remains valid keeps its original source instant. There is no clinical,
emotion-quality, superiority, leaderboard, rank, penalty, notification pressure,
or entitlement effect. Hiding the gallery changes presentation only.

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

## Amendment 2026-12-19: one earned notice

Owner-approved: the owner receives one in-app `ACHIEVEMENT_EARNED` notice the
first time each definition is seen as `EARNED`. The reminder scheduler evaluates
the garden catalog from the activity facts it already reads (about one minute
after the activity). Migration 36 adds an exactly-once ledger
(`achievement_notice`, one row per owner and definition) and
`achievement_preference.notices_baselined_at`. The first evaluation records every
already earned definition silently, so deployment never notifies past awards.
There is no repeat after correction and re-earning, no streak-loss or progress
reminder, and no push. A hidden gallery or a disabled milestone notification
group records the definition silently and it is never sent later. Quiet hours or
disabled in-app notifications only delay the evaluation. Status, unlock instants and the
read model are unchanged; the ledger only prevents duplicate notices.
