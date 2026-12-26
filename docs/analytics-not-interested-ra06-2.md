# Analytics: "Not Interested" and Undo (Milestone RA06.2)

Verification date: 2026-11-26.
Status: VERIFIED_LOCAL (one Windows workstation with Docker Desktop; the CI workflow was not run remotely).
Suites, mutants, gate and the real-stack run: see "Verification" in `docs/analytics-watchlist-events-ra06-1.md`.

## Scope

RA06.2 adds "Không quan tâm" per profile: a list of hidden titles with undo, stored by Core and applied by Core to
every recommendation it serves. The topic, migrations and Analytics projection are RA06.1's.

Done condition (plan): a hidden title disappears from the main recommendations and from the fallback even if
Analytics has not processed the event yet.

| Change | Kind |
| --- | --- |
| `core-community.v1.json` 1.0.0 → 1.1.0: `GET/PUT/DELETE /v1/profiles/{profileId}/hidden-titles[/{contentId}]`, schema `HiddenTitle` | additive |
| `core-analytics.v1.json` 1.2.0 → 1.3.0: recommendation responses leave out hidden titles (shapes unchanged) | behaviour, documented |
| `core.engagement.v1`: `TitleHidden`, `TitleUnhidden` | additive (same schema as RA06.1) |
| Core `V10`: table `hidden_titles(profile_id, content_id, hidden_at)`, cascade with the profile | schema |

## API (Core)

| Request | Answer |
| --- | --- |
| `PUT /v1/profiles/{profileId}/hidden-titles/{contentId}` (CSRF) | 204. Only a published movie or series: unknown or unpublished → 404, season or episode → 400. Hiding a hidden title again changes nothing and emits nothing. |
| `DELETE /v1/profiles/{profileId}/hidden-titles/{contentId}` (CSRF) | 204, the undo. Works whatever the title's publication is now; undoing a title that is not hidden changes nothing. |
| `GET /v1/profiles/{profileId}/hidden-titles?limit&offset` | the hidden titles Core shows publicly, newest first: `{contentId, kind, title, hiddenAt}`. An unpublished one reappears if it is published again. |

Another account's profile is 404 on every route, as for the watchlist. Real changes of the two lists together are
limited to 60 per account in 10 minutes; beyond that the request answers 429 `RATE_LIMITED` with `Retry-After` and
changes nothing (RA06.1 review finding R1). The watchlist and the hidden list are
independent: neither changes the other. Every real change is a `core.engagement.v1` event on the profile's shared
version sequence (RA06.1).

## Filtering (Core)

`AnalyticsReadAccess` reads the profile's hidden titles in the transaction that builds the response, after the HTTP
call to Analytics. A hide committed before that read is applied, whatever Analytics knows.

| Response | Effect |
| --- | --- |
| V1 `GET /v1/profiles/{id}/recommendations` | Analytics' candidates minus the hidden titles |
| V2 lists (personal, similar, popular, new) | same; reasons of the remaining titles unchanged |
| All of Analytics' titles hidden | `FALLBACK` with `NO_VISIBLE_CANDIDATES` |
| Fallback (failure, stale, invalid, nothing visible) | personal and new: Core's newest titles minus the hidden ones (`CatalogQueries.newestRecommendable(limit, profileId)`); popular and similar: empty, as before |

No list is padded: with hidden titles among Analytics' 100 candidates a list may hold fewer titles than asked.
A hidden title used as the seed of a SIMILAR list is still accepted; only the results are filtered.

## Analytics

Analytics applies `TitleHidden` / `TitleUnhidden` to `profile_title_marks` (list `HIDDEN`) with RA06.1's
latest-version rule, and `ProfileRecommendations` leaves out `completed ∪ hidden` from V1 and all four V2 lists. That
keeps hidden titles from taking ranked positions once the event is processed; Core's filter is what makes the hide
immediate. The algorithm version stays `rules-v1`: the ranking rules did not change, the profile's own exclusions did.

## Verification

Shared with RA06.1; see `docs/analytics-watchlist-events-ra06-1.md`. RA06.2-specific cases:
`EngagementEventsIntegrationTest` (hide rules, undo of an unpublished title, list order and shape, CSRF),
`AnalyticsReadIntegrationTest` (+2: V1 filter, `NO_VISIBLE_CANDIDATES`, fallback, undo, other profile unaffected, a
hide committed during the Analytics call), `AnalyticsRecommendationListIntegrationTest` (+2, each for all four V2
lists), and the Analytics recommendation suites (hidden absent from every list, back after undo, an old undo does not
un-hide, watchlist marks change nothing).

## Limits

- No web UI yet: the buttons, pending/error states and undo in the page are RA06.4.
- RA06.5 hardening (concurrent hide/undo with late responses, old events after undo, Analytics outage) is not done.
- The filter reads all of a profile's hidden titles on each recommendation request; no cap on the list size.
- Hiding is per profile and does not affect search, catalog browsing, history or "continue watching" (RA06.3).
- Local evidence only; the CI workflow was not run remotely.
