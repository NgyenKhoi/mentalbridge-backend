# Support Guide resource map v2

Status: implemented for controlled development/demo use. Product Owner approved
on 2026-12-20 that new Support Guides choose resources from the characteristics
of the PHQ-9/GAD-7 items, from which items dropped since the previous screening
episode, and from the latest reassessment self-report, so a reassessment that
stays in the same band still gets a more specific Guide. This is product and
implementation authority only; it is not clinical review or production approval.

- Version: `mb-support-guide-resource-map-v2` (`SupportGuideFeatureSelector`).
  Supersedes [v1](support-guide-resource-map-v1.md) for new Guides whose two
  domains are both Minimal or Mild.
- Owner: Care. Applies only when a NEW Support Guide is materialized. Saved
  Guides are never re-selected, truncated or rewritten.
- Guide envelope `mb-support-guide-capstone-v1`, database schema and API
  contracts are unchanged. As in v1, the map version is not persisted; the saved
  exact resource ID, content version and eligibility publication are the audit
  trail.

## Scope

- Both domains Minimal or Mild: the v2 rules below.
- Any domain Moderate or above: the v1 row for the band pair, unchanged. These
  rows are the professional lists (`ANXIETY_PROFESSIONAL`, `MOOD_PROFESSIONAL`,
  `BOTH_*`), so professional pairs keep specialist-first resources and copy.
- Safety and pathway stay independent of resources. PHQ-9 item 9 is never a
  feature input ([combined meaning draft](combined-screening-meaning-draft-v1.md),
  [PHQ-9 policy](phq9-screening-and-safety-policy.md)); GAD-7 items never infer
  risk ([GAD-7 policy](gad7-screening-policy.md)).
- Eligibility is unchanged: every candidate goes to Content
  `resource-eligibility:resolve` with `PRIMARY`, its own domain, that domain's
  saved level and pathway, `vi-VN`. At most two resources are kept.

## Features

A feature score is the sum of the listed items' answer values (0 to 3 each).
Candidates are in order; all are MB-556 reviewed catalogue items with a PRIMARY
Minimal/Mild self-guided declaration
(`content-notification-service/migrations/review1/6_seed_mb556_reviewed_resource_catalogue.sql`).
Content versions: `…0201@1`, all others `@0`.

| Domain | Feature | Items | Candidates |
| --- | --- | --- | --- |
| Depressive (PHQ-9) | ACTIVITY | 1, 4, 8 | `…0208` Bắt đầu bằng một hoạt động nhỏ |
| | SELF_VIEW | 2, 6 | `…0210` 7 câu hỏi để nhìn lại một suy nghĩ khó chịu; `…0214` Video: Nhìn lại những suy nghĩ chưa hữu ích |
| | BODY_RHYTHM | 3, 5 | `…0208`; `…0205` Hiểu các dấu hiệu thường gặp của trầm cảm |
| | FOCUS | 7 | `…0205` |
| Anxiety (GAD-7) | WORRY | 2, 3, 7 | `…0211` Dành một khoảng thời gian riêng cho nỗi lo; `…0209` Giải quyết một vấn đề theo từng bước |
| | TENSION | 1, 4, 5 | `…0201` Thở chậm trong 5 phút; `…0213` Video: Thở chánh niệm ngắn |
| | IRRITABILITY | 6 | `…0203` Nhận biết, gọi tên và đưa sự chú ý trở lại; `…0202` Grounding: quay về với hiện tại |

Domain fallback when every feature of the domain scores 0: Depressive `…0208`,
`…0205`; Anxiety `…0201`, `…0206` Hiểu lo âu và những dấu hiệu thường gặp.

## Inputs

1. The current evaluation's PHQ-9 and GAD-7 answers.
2. Previous episode: the user's latest COMPLETED screening episode (either
   purpose) completed before the episode that produced the current evaluation
   (before now when no episode did). Its answers give `delta = current − previous`
   per feature. None: no deltas.
3. Previous Guide: resources saved on the Guide of the previous episode's
   evaluation, if one exists.
4. Feedback: `current_experience` of the user's latest non-deleted
   `reassessment_self_report` authored after the previous episode completed
   (`BETTER`, `ABOUT_THE_SAME`, `MORE_DIFFICULT`, `UNSURE`). None: no feedback.

## Selection rule

1. Rank the scoring features (score > 0) of each domain: not improved (no
   previous, or delta ≥ 0) before improved (delta < 0); then score, highest
   first; then table order.
2. Slots: when both domains have a scoring feature, one resource per domain,
   the domain whose top-ranked feature scores higher first (tie: Depressive
   first). When one domain has, two from it: its first and second features, or
   the first feature twice (next candidate) when it has only one. When neither
   has, one fallback per domain, Depressive first.
3. Resource for a feature:
   - not improved and feedback `BETTER` and a previous-Guide resource is among
     the feature's candidates: keep that resource;
   - not improved and any other feedback or none: the first candidate not in
     the previous Guide;
   - otherwise, or when the rule above finds none: the first candidate not
     already chosen.
4. The eligibility batch is the chosen candidates, then every scoring feature's
   candidates in rank order, then the fallbacks, deduplicated. Keep the first
   two `ELIGIBLE` results in that order, as in v1; status rules are v1's.

## Worked example (owner demo user A)

| Episode | PHQ-9 items 1–9 | GAD-7 items 1–7 | Guide |
| --- | --- | --- | --- |
| Day 1 | 1,1,1,1,1,2,1,0,0 (8, Mild) | 2,2,1,1,0,1,0 (7, Mild) | `…0210`, `…0211` (SELF_VIEW 3, WORRY 3) |
| Reassessment, feedback `BETTER` | 1,1,1,1,0,1,1,0,0 (6, Mild) | same (7, Mild) | `…0211`, `…0208` |
| Reassessment, other or no feedback | same | same | `…0209`, `…0208` |

On reassessment SELF_VIEW (3 → 2) and BODY_RHYTHM (2 → 1) improved, so mood
moves to ACTIVITY; WORRY did not improve and now ranks first overall.

## Open follow-ups

- Domain/clinical review of the feature groups and candidates remains a release
  gate, as for v1 and the draft.3 meaning copy.
- `…0201@1` resolves only where a reviewed publication for version 1 exists;
  otherwise later candidates are used (v1 known gap).
- The reassessment self-report is often written after the reassessment
  screening; it counts only if it exists when the Guide is materialized.
