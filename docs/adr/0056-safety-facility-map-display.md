# ADR 0056: Map display of nearby safety facilities

- Status: Accepted by owner for sd-map-1218 (owner request 2026-12-18: show the user's position and nearby facilities on a map; provider Goong)
- Date: 2026-12-18
- Decision ID: `MB-SAFETY-DIRECTORY-MAP-001`
- Amends: [ADR 0055 / MB-SAFETY-DIRECTORY-GEO-001](0055-opt-in-location-nearest-safety-facilities.md), its "no response exposes public facility coordinates" and "no maps" clauses

## Context

ADR 0055 ranks reviewed facilities by distance from a rounded, ephemeral browser
location but shows them only as a list. The owner asks to see the user's position
and the nearby facilities on a map. Goong is chosen over Mapbox: it is a Vietnamese
provider whose base map shows Hoàng Sa and Trường Sa as Vietnamese territory, as
Vietnamese map regulation expects, and its Vietnamese address data matched the
reviewed inventory within about 130 m (owner check 2026-12-18).

## Decision

Content's public directory entry and Care's relayed entry carry an optional,
nullable `location` with the reviewed facility coordinates. These are public
reference data that ADMIN review already covers; hotlines and facilities without
a reviewed pair return null. Care fails closed on an out-of-range pair. User
coordinates remain absent from every response, log, error, cache and event.

The web may draw a map of the listed facilities and the user's rounded pair, which
it already holds; the pair is never sent anywhere except the existing lookup. The
map is loaded only after a deliberate user action ("Xem trên bản đồ"), never on page
load, and the list stays the complete, accessible result. Loading tiles tells Goong
which map area is on screen and the requesting site origin (the browser's default
cross-origin referrer policy sends the origin, not the `/safety-directory` path).
The page says so in one line next to the map control. The tile key is served at
runtime from `GOONG_MAPTILES_KEY`, restricted to MentalBridge origins at Goong,
and separate from the server-only `GOONG_API_KEY`. No user input is geocoded or reverse
geocoded, and 112/115 never wait for the map.

Facility coordinates may be checked against Goong Places by staff tooling. That
sends only public facility names and addresses, and a changed seed pair still
clears review under ADR 0055.

## Compatibility

Both OpenAPI documents add an optional field (Content 1.15.0, Care 1.17.0). Care
ignores unknown Content fields, and the web validator accepts entries with or
without `location`, so any deploy order works. Without a tile key the web shows the
list only. Rollback removes the map control; the additive field may stay.

## Alternatives

- Mapbox: free tier is larger, but its OpenStreetMap-based base map has labelled the
  Paracel and Spratly islands in ways Vietnam has penalised other providers for.
- Load the map automatically with the results: rejected; it would send the user's
  area to a third party on a crisis page without a choice.
- Static map image from the server: hides the third party from the browser, but
  needs the user's pair on the server beyond the immediate lookup, which ADR 0055 forbids.
