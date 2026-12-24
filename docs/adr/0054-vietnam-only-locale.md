# Vietnam-only locale for timezone and language

- Decision ID: `MB-VN-LOCALE-001`
- Status: Accepted product direction
- Decision date: 2026-11-29
- Owner: Consultation (profile, availability, discovery); Content-notification (quiet hours)
- Authority: Product owner's request that the product serve only Vietnamese users, with every time shown in Vietnam time

## Decision

MentalBridge serves Vietnamese users only. Every time in the product is Vietnam time (`Asia/Ho_Chi_Minh`, UTC+7) and the working language is Vietnamese (`vi`).

User interfaces no longer ask for or show a timezone or a language:

- the specialist profile and approved-amendment forms send `languages: ["vi"]` and `timezone: "Asia/Ho_Chi_Minh"`;
- availability publishing always sends `Asia/Ho_Chi_Minh` and no longer uses the browser's zone;
- specialist discovery has no language filter;
- notification quiet hours always use `Asia/Ho_Chi_Minh`;
- admin review, amendment diffs, public specialist details and specialist dashboards do not display language or timezone.

## Compatibility

Contracts, database columns and validation stay unchanged. The fields keep their stored values, and new writes carry the fixed values above. Existing rows that hold other languages or zones remain valid and are not migrated.

In discovery ordering ([ADR 0027](0027-approved-online-specialist-discovery.md)), the language-match and timezone-compatibility factors become constant while every request carries the same values. The order is then decided by compatibility and availability.

This decision prospectively amends the user-facing parts of [ADR 0014](0014-appointment-specialist-and-consultation-continuity.md) (public profile fields), [ADR 0019](0019-online-specialist-availability.md) (availability timezone choice), [ADR 0027](0027-approved-online-specialist-discovery.md) (language filter) and the language list in [ADR 0041](0041-specialist-credential-review.md). A later multi-region release must reopen this ADR before showing these fields again.
