# Opt-in selected Text context for Voice

Prospective MB-806 consent amendment: [ADR 0050 / MB-TWO-LEVEL-AI-CONSENT-001](0050-two-level-ai-consent.md)
narrows existing current `AI_PROCESSING` v2 grants to L1 conversation and requires
new dependent `AI_CONTEXT_PROCESSING` v1 for personal sources, analysis and
accompaniment. Historical notices/decisions remain immutable. Voice retains L1
plus its separate Voice grant and eligible empty-kind Text handoff. The
fixui-1218 amendment below prospectively advances Voice v2 to v3 and expands
only the bounded context budgets.


- Decision ID: `MB-TEXT-VOICE-HANDOFF-001`
- Status: Accepted for MB-790 implementation by Product Owner, 2026-11-02.
- Owners: Journal/AI (context and authorization), Care (consent), Web (choice).
- Supersedes prospectively only the no-Text-history clause of
  [MB-AI-VOICE-COMPANION-001](0046-ai-voice-companion-contract.md).

## Decision

Voice can continue the explicitly selected, owner-authorized Text conversation.
The choice is off by default for each call. Voice-only remains available. It
does not authorize Journal, screening, SupportPlan, resource or other private
history retrieval. Journal/AI uses the MB-789 shared guidance with channel style
and untrusted context kept separate from system instructions.

Care publishes `ai-voice-processing-capstone-v2`. Every Voice user must accept
this current notice before their next call, even for voice-only calls. Existing
AI_PROCESSING remains unchanged and is also required. Historical Voice v1 grants
and exact idempotent replays retain their original version and are not current;
they are never relabeled or migrated to v2. Reusing a key with a different
version remains a conflict. Revocation still stops processing and clears RAM.

## Bounded handoff

The server selects at most two latest complete adjacent USER/ASSISTANT pairs,
at most 1,200 UTF-8 bytes including JSON framing. Both messages must have empty
`contextKinds`. Selection stops at an unsafe or oversized pair instead of
silently reaching back to an older topic. No LLM summary is generated.

An owner-bound signed ticket contains selectors, snapshot hash, nonce, version
and a fixed 120-second expiry, never message content. Preparation checks current
eligibility and does not reserve Voice quota. At admission, Journal verifies
ownership, unexpired conversation, unchanged snapshot and both consents again.
The ledger consumes the ticket hash atomically with session/quota admission;
one ticket cannot authorize a different session, key or owner, including after
settlement. An exact accepted start retry preserves the original intent.

The selected seed remains in the issuing process RAM, then moves once into
the authorized Voice context. It shares the existing four-pair/2,000-byte
context budget with current-call turns. Oldest selected pairs are trimmed first
when necessary; the runtime input-token authorization remains authoritative.
Termination, consent loss, expiry and shutdown purge context. Restart or routing
to another process without that RAM fails closed; there is no database content
fallback. Deployment must retain process affinity for handoff preparation,
admission and turns. The pilot remains limited to two concurrent calls.

## Compatibility and rollout

Migration 016 adds only an optional 43-character HMAC reference and a partial
unique index to Voice sessions. It preserves creation-bound 30-day metadata
retention, quota, entitlement, prices, legacy empty-start fingerprints and
historical campaigns. Down migration refuses while bound session rows exist;
disable the feature for rollback and retain the compatible schema until those
rows expire through the normal reconciler.

Deploy the owner migration and coordinated Care/Journal contracts before Web.
Since MB-846d (owner decision 2026-11-23) the handoff is always available and
`JOURNAL_AI_VOICE_TEXT_HANDOFF_ENABLED` is removed. It does
not enable Voice admission, providers or agents. Old Voice v1 clients must
refresh to obtain and accept the v2 disclosure. Web sends only the selected ID,
then the opaque ticket; it never supplies a summary or message array. An unknown
admission outcome retries only the original key/body, never silently falls back
to a new voice-only call. Definite preparation failure offers an explicit
voice-only action. Session `contextMode` confirms preparation, not model use.

This decision authorizes implementation, not a new live campaign, staging or
merge. Recording, transcript persistence, content logging and exports remain
off. Provider routing, quota ceilings and safety decisions are unchanged.

## Voice write-back amendment (owner decision 2026-11-25)

Amends the "transcript persistence remains off" clause above for handed-off
calls only. When a Voice session that consumed a Text handoff ends (user end,
expiry, failure or revocation), Journal appends the pairs spoken in that call,
in order, to the same owner's unexpired source conversation. Each user
transcript and Mầm reply becomes a normal encrypted Text message (same envelope
and AAD) marked `channel: VOICE`; the handed-off Text pairs are not copied
again. A safety response is written as spoken, like Text. The append is
fenced once per `voiceSessionId`, respects the 400-message bound and never
crosses owners. Voice-only calls persist nothing. Voice metadata collections,
logs, replay snapshots and events still carry no transcript. The source
conversation reference stays in process RAM; a restart before the call ends
loses the RAM pairs, so nothing is written (no database content fallback).
Migration 024 adds the optional `channel` and `voiceSessionId` message fields.

## fixui-1218 context budget and consent amendment (owner decision 2026-12-18)

This prospective amendment supersedes the two-pair / 1,200-byte handoff and
four-pair / 2,000-byte shared context clauses above. Journal/AI now selects the
latest **four** complete adjacent eligible USER/ASSISTANT pairs within **4,000
UTF-8 bytes including JSON framing**. A conversation with three pairs around
1.9 KB is handed off whole. Selection still stops at an unsafe, incomplete or
oversized pair without skipping backward to an older topic or generating a summary.

Selected Text and current-call pairs share **eight pairs / 6,000 UTF-8 bytes**.
The byte calculation includes JSON framing, the current input and the existing
128-byte reserve. Oldest selected Text is removed first; once exhausted, oldest
current-call pairs are removed. Existing runtime input-token authorization and
provider limits remain independently authoritative and do not increase.

Care publishes immutable `ai-voice-processing-capstone-v3`, next to unchanged
v1/v2 notices. Its Vietnamese disclosure says “tối đa bốn cặp tin nhắn gần đây”.
Every caller, including voice-only users with a prior v2 grant, must explicitly
accept v3 once before further Voice access; effective L1 remains separately
required and L2 never broadens Voice sources. V1/v2 decisions remain immutable,
non-current and eligible only for exact idempotent replay; changed-version key
reuse remains a conflict, and fresh historical-version writes are rejected.
Journal/AI eligibility, fresh Care authorization and handoff tickets require v3.

This expands only the bounded context allowance. Existing opt-in choice, source
exclusions, ownership, snapshot binding, ticket lifetime and single consumption,
RAM purge, write-back amendment, quotas, retention, provider routing, safety
and rollout authority are unchanged. Deploy coordinated Care and Journal/AI
contracts before the web consumer, which syncs both contracts and updates its
Voice consent constant and copy. No database shape change or migration is needed:
consent decisions already store a version string and notices live in resources.
