# ADR 0055: Opt-in location for nearest safety facilities

- Status: Accepted by owner for sd-geo-1218
- Date: 2026-12-18
- Decision ID: `MB-SAFETY-DIRECTORY-GEO-001`
- Amends: [ADR 0018 / MB-VN-SAFETY-DIRECTORY-001](0018-reviewed-vietnam-safety-directory.md), its no-coordinate/no-distance clauses prospectively
- Amended by: [ADR 0056 / MB-SAFETY-DIRECTORY-MAP-001](0056-safety-facility-map-display.md) (facility coordinates in responses, opt-in map)

## Context

The owner requests nearby reviewed facilities when a web user grants foreground
browser location, retaining the existing manual/province fallback and immediate
112/115 content. Directory review authority and the Care safety fallback remain
unchanged. AI does not select or rank these results.

## Decision

Content owns optional facility coordinates, validated as both-or-neither numeric
latitude/longitude in their geographic ranges. An admin coordinate edit follows
the existing content PATCH rule: increment the version, deactivate and clear
review/verification. Omitted PATCH location preserves it; explicit null clears it.
Seed enrichment uses the reviewed coordinate inventory, skips LOW confidence,
updates only absent pairs and never confers review or activation. Changing seeded
content invalidates existing review rather than silently retaining approval.

Lookup accepts exactly one selected province, manual area or `nearLocation` pair.
Browser and backend round the user pair to two decimals before use. Care and
Content validate finite numbers and ranges. The pair exists only for the
immediate read: no persistence, logging, analytics, events, caches or error echo.
Care's dedicated Feign client disables payload logging. No response exposes
user coordinates or public facility coordinates.

SQL haversine distance uses Earth radius 6371.0088 km and the rounded origin.
Only CURRENT, coordinate-bearing facilities enter the distance ranking, ordered
by distance then UUID, limited to 20 without a radius cap. CURRENT NATIONWIDE
records follow once each with null distance, including those with coordinates.
Without an eligible coordinate-bearing facility, the result is EMPTY with no
entries; fixed 112/115 remain available independently.
Location responses have null resolved province/district codes, nullable numeric
`distanceKm` and wording “Cơ sở gần vị trí bạn chia sẻ”. Area lookup keeps its
existing ordering and wording and returns null distance. The web may show
“Nơi hỗ trợ gần bạn” and “cách khoảng N km” only for a location lookup.

Care always returns its local safety copy and distinguishes dependency failure
from an empty directory. Foreground permission failure, denial, unsupported API
or timeout at eight seconds retains manual area selection. 112/115 never wait
for location or optional services. No background/continuous tracking, IP lookup,
reverse geocoding, maps, mobile implementation or automatic third-party contact
is introduced.

## Compatibility and migration

The owner migration adds nullable columns and constraints; existing entries and
area requests remain valid. Facility coordinates require review of the exact
new record version before publication. Public distance is additive and nullable;
the request adds a third exclusive input. Both Content and Care OpenAPI change
together. The web consumer in `D:/mb-fixui` must run `npm run contracts:sync`
against this backend worktree before adopting these fields. Old area clients
keep working; new location clients deploy only after the providers.

The admin schema explicitly models nullable review timestamps and facility
location rather than inheriting the closed public-entry schema. Old migrations
and historical review records are unchanged; a rollback leaves additive columns
in place and disables the new client behavior.

## Alternatives and consequences

- Province-only lookup remains the fallback, but cannot order by distance.
- Precise retained locations and external geocoding are rejected for privacy and scope.
- Straight-line distance is inexpensive and deterministic, but is approximate,
  does not establish travel time, and depends on reviewed facility coordinates.
- Missing coordinates exclude a facility from near results while retaining area
  visibility. Seeding does not remove the need for accountable ADMIN review.

The [policy amendment](../policies/vietnam-safety-directory-policy-v1.md#opt-in-foreground-location-amendment-2026-12-18)
defines privacy, review and display limits. Existing national-contact approval
and PHQ-9 item-9 semantics are unchanged.
