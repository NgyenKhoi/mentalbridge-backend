# Vietnam safety directory policy v1

## Policy metadata

| Field | Value |
| --- | --- |
| Policy ID | `MB-VN-SAFETY-DIRECTORY-001` |
| Policy version | `1.2` |
| Status | `WEB 112/115 CONTENT APPROVED; REAL AREA-DIRECTORY CONTENT UNAPPROVED` |
| Decision date | 2026-09-17 |
| Fixed web content amendment date | 2026-09-25 |
| Directory owner | Content/Notification |
| Safety trigger and fallback owner | Care |
| Review authority | Authenticated `ADMIN` |
| Fixed web content authority | Product Owner under ADR 0024 |
| Verification cadence | 90 days |
| Applies to | Selected/manual Vietnam areas and opt-in foreground location lookups |
| Decision | [ADR 0018](../adr/0018-reviewed-vietnam-safety-directory.md), amended by [ADR 0024](../adr/0024-global-anonymous-crisis-support.md) and [ADR 0055](../adr/0055-opt-in-location-nearest-safety-facilities.md) |
| Opt-in location amendment | 2026-12-18, story sd-geo-1218 |

This policy approves the directory shape and behavior needed for implementation.
It does not approve any real area-specific facility or hotline record,
emergency dispatch by MentalBridge, or guaranteed response. ADR 0024 separately
approves the fixed national `112` and `115` web content described below; those
nationally assigned services are not area-directory records.

### Real inventory status

- 2026-12-17: initial reviewed inventory for 01/48/79 prepared from official
  sources, pending owner sign-off. Seed
  `content-notification-service/migrations/review1/12_seed_safety_directory_reviewed_inventory.sql`
  imports 11 `FACILITY` rows (Hà Nội 5, Đà Nẵng 2, TP. Hồ Chí Minh 4), one
  source URL each, inactive and unreviewed. Each row reaches user lookup only
  after an `ADMIN` re-checks it against its source and calls the review action,
  which records the reviewer and starts the 90-day window. This note does not
  record owner approval.

## Directory record schema

Every versioned directory record contains:

| Field | Rule |
| --- | --- |
| `directoryEntryId` | Stable UUID; never reused for another organization or service |
| `recordVersion` | Monotonically increasing optimistic-lock and review version |
| `name` | Reviewed user-visible name, 1–200 characters after trimming |
| `type` | `FACILITY` or `HOTLINE`; no clinical capability is inferred from type |
| `phone` | Reviewed user-visible contact string, 1–64 characters; never synthesized or reformatted into a different number |
| `address` | Reviewed address up to 500 characters; required for `FACILITY`, nullable for a non-location `HOTLINE` |
| `location` | Optional facility latitude/longitude pair, each numeric(8,5), latitude −90..90 and longitude −180..180; both present or both absent. Facility content, never a stored user location. |
| `coverage` | Non-empty reviewed set of `NATIONWIDE`, province, or district area references from one versioned area vocabulary |
| `active` | Administrative publication switch; insufficient by itself for lookup eligibility |
| `sourceName` | Accountable source or issuing organization, 1–200 characters |
| `sourceReference` | Stable source URI or controlled evidence reference, up to 2,000 characters |
| `sourceRetrievedAt` | UTC instant at which the source evidence was obtained |
| `sourceChecksum` | Optional SHA-256 of retained evidence when the source artifact can be lawfully retained |
| `reviewedBy` / `reviewedAt` | Administrator and UTC instant approving the exact record version |
| `verifiedBy` / `verifiedAt` | Administrator and UTC instant confirming the contact and coverage against its source |
| `seedKey` | Nullable immutable controlled-seed provenance key; never accepted from public/admin create requests |
| `createdAt` / `updatedAt` | UTC persistence instants |

Province and district references use canonical codes plus reviewed display
labels from the same versioned Vietnam area vocabulary. District is nullable
for province-wide or nationwide coverage. A free-text address is not used as a
geospatial coordinate or proof of coverage.

## Review and freshness

Only `ADMIN` may change or review directory records. Publication requires all
required fields, source evidence, `reviewedBy`, `reviewedAt`, `verifiedBy`, and
`verifiedAt`. A review or verification instant cannot be in the future.

An entry is `CURRENT` only while:

```text
active
AND exact version reviewed
AND exact version verified
AND verifiedAt <= now < verifiedAt + 90 days
```

At `verifiedAt + 90 days` it becomes `STALE`. Stale, inactive, unreviewed, or
unverified records are excluded from user lookup. Admin views retain them with
their reason and history. Changing `name`, `type`, `phone`, `address`,
`coverage`, `location`, or source provenance creates a new version and clears current
review/verification eligibility until that version passes review again.

Reverification records the administrator, time, exact version, source evidence,
and outcome. Deactivation is immediate for new lookups and does not erase audit
history. The implementation must use server time and deterministic boundary
tests; a client clock never decides freshness.

## Seed process

Schema migrations create structure only. Controlled directory data uses a
separate, idempotent owner seed with stable UUIDs and `seedKey` values; it must
reject drift for an already applied key.

- Local/test demo seeds use visibly labelled synthetic, non-dialable contacts
  and synthetic addresses. They never claim to be real current services.
- A real initial Vietnam dataset requires a reviewed evidence inventory, source
  retrieval metadata, an accountable administrator decision, and the same
  90-day verification rule before activation.
- Importing a row never grants review or active status by itself. Missing or
  failed evidence leaves it unavailable to user lookup.
- Production does not run a demo seed. A production seed is a separately
  approved versioned content release, not an environment bootstrap shortcut.
- Updating a seed creates a new reviewed record version; it never overwrites
  historical review evidence.

## Area lookup

The user deliberately supplies one coarse area using either a supported
province/district selector or manual text. Selected values carry canonical area
codes. Manual text may resolve only through reviewed aliases in the versioned
area vocabulary; ambiguous or unmatched input is not geocoded or guessed.
Matching ignores case, Vietnamese diacritics and administrative prefixes
(quận, huyện, thị xã, phường, xã, thành phố, tỉnh). Comma-separated parts
must each match an alias and together name one area. The vocabulary includes
the districts in use before the 1 July 2025 reform, each resolving to its
province only, so a district name returns the province's records.

Lookup returns only `CURRENT` records whose reviewed coverage contains the
selected area. Nationwide records may accompany an area result but remain
labelled nationwide. Area ordering remains deterministic by name then UUID,
with null `distanceKm`. Area wording remains “Cơ sở trong khu vực đã chọn”.

### Opt-in foreground location amendment (2026-12-18)

Exactly one of `provinceCode`, `manualLocation`, or `nearLocation` is accepted;
`districtCode` requires `provinceCode`. With foreground permission the browser
may send one location pair, rounded to two decimals (approximately one kilometre).
Care validates finite numeric values and ranges and rounds before forwarding;
Content validates again and rounds before using SQL parameters. Neither raw nor
rounded user coordinates enter persistence, request/response logs, errors,
analytics, events, caches or review history. Only the in-memory immediate
lookup uses them. User coordinates are never echoed in the response.

Content selects only CURRENT, source-backed facilities with coordinates,
ordered by haversine great-circle kilometres (Earth radius 6371.0088 km), then
stable UUID, with at most 20 facilities and no radius cap. CURRENT NATIONWIDE
records follow once each, with null `distanceKm`, even if they have facility
coordinates. Resolved province/district codes are null. Entries without
coordinates remain available to area lookup. If no coordinate-bearing facility
is eligible, the location result is `EMPTY` with no entries; nationwide entries
only accompany a non-empty nearby-facility result. Fixed 112/115 remain available.

Location lookup wording is “Cơ sở gần vị trí bạn chia sẻ”; the web may label the
section “Nơi hỗ trợ gần bạn” and display “cách khoảng N km” (one decimal below
10 km, whole kilometres above). This is approximate straight-line distance,
not travel distance or a guarantee of suitability or response. Area lookup
never uses this wording.

The web keeps 112/115 available immediately. Denied, unsupported, failed or
eight-second timed-out geolocation falls back to the existing area selector,
without calling the location endpoint. Background tracking, IP location and
reverse geocoding are outside scope; maps follow the amendment below. Coordinate seed enrichment
skips LOW-confidence rows, never grants review or activation, never overwrites
an existing coordinate pair, and invalidates review when it changes content.

The browser does not request background location permission. Care and Content
do not persist user coordinates. Raw manual-location text is not written to
assessment records, events, analytics, or logs; only an accepted canonical area
code may be used for the immediate lookup and privacy-reviewed aggregate
operational metrics.

### Map display amendment (2026-12-18, ADR 0056)

Lookup entries may carry the reviewed facility `location` (null for hotlines and
unreviewed points). The web may show those facilities and the user's rounded pair
on a Goong map only after the user taps "Xem trên bản đồ"; the list remains the
complete result and 112/115 never wait for it. One line beside the control says
the map is loaded from Goong, which then sees the displayed area and the site
origin, never the page path or the coordinates through an API. The tile key is
runtime configuration restricted to MentalBridge origins. No user input is
geocoded. Staff may check facility coordinates against Goong Places; a changed
pair clears review.

## Safety triggers and fallback

Positive PHQ-9 item 9 under its versioned rule and explicit “Tôi cần hỗ trợ
ngay” open the same flow. The explicit action requires no assessment. Both are
available to anonymous, `FREE`, `PLUS`, and `PREMIUM` users without AI or paid
entitlement checks. A screening band alone does not trigger this flow.

Care always owns and returns the approved local safety guidance. It may enrich
that response with a bounded synchronous Content lookup. The composition
distinguishes `RESULTS`, `EMPTY`, `INVALID_AREA`, and `UNAVAILABLE`; every state
retains the Care fallback and must not imply that no help exists.

The controlled-Capstone fallback remains:

> Nếu bạn cảm thấy mình không an toàn hoặc có nguy cơ gây hại cho bản thân, hãy chủ động liên hệ dịch vụ khẩn cấp hoặc cơ sở y tế phù hợp tại khu vực của bạn.

The reviewed fixed web release `mb-crisis-support-vi-vn-v1` displays `112` as
`Tổng đài khẩn cấp quốc gia` with the official `24/7` service-hours statement,
followed by `115` as `Cấp cứu y tế`. Both numbers are visible without login,
assessment, area selection, form submission, or an optional-service request.
Their official source references and 2026-09-25 review date are fixed by ADR
0023 and must be rechecked at least every 90 days. A new number or changed claim
requires a new reviewed content version. Each real area-directory record still
requires its existing domain, legal, privacy, content, and operational gates.

## Prohibited behavior

The feature never automatically calls, opens a call without a deliberate user
action, shares location with third parties (the user-started map in ADR 0056
shares only the displayed map area), sends a safety email, notifies a third party, starts
background geolocation, diagnoses, stratifies suicide risk, promises 24/7 human
monitoring, or guarantees that a listed service will respond. AI, Kafka, Redis,
WebSocket, email, and notification delivery are not dependencies of the safety
decision or fallback.

## Implementation and evidence gate

Controlled-demo runtime is publishable only while all of the following agree and pass; real content and production release remain separately gated:

- additive Content provider and Care composition OpenAPI contracts;
- append-only Content persistence, review history, seed provenance, and data
  dictionary;
- Care deadline, response validation, empty/error fallback, and both triggers;
- frontend area input, results, empty, invalid, stale-safe, unavailable, and
  accessible keyboard/screen-reader states;
- provider, consumer, fixture-browser, and live cross-stack tests classified
  truthfully; and
- privacy/safety review of real content before any real record is enabled.
