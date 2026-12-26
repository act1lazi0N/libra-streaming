# Analytics: Watchlist Events and Bootstrap (Milestone RA06.1)

Verification date: 2026-11-26.
Status: VERIFIED_LOCAL (one Windows workstation with Docker Desktop; the CI workflow was not run remotely).

## Scope

RA06.1 makes the watchlist an input of Analytics: every real change becomes a versioned event written in Core's
transaction, Analytics applies it with "latest version wins", and a rebuilt Analytics recovers the watchlists that
existed before the topic did.

Done condition (plan): retrying an operation creates no false change; an old remove never overrides a newer add; a
snapshot never loses a change that is happening at the same time.

Contract and migration changes:

| Change | Kind |
| --- | --- |
| New topic `core.engagement.v1`, schema `contracts/events/core-engagement.v1.schema.json` (V1 envelope) | additive |
| `contracts/fixtures/analytics-v1`: 9 `engagement-*` fixtures (4 valid with Core producers, 4 schema-invalid, 1 semantic-invalid), 88 in total | additive (V1 corpus is append-only) |
| `core-internal-analytics.v1.json` 1.0.0 → 1.1.0: `GET /internal/v1/analytics/events/engagement` | additive |
| `core-community.v1.json` 1.0.0 → 1.1.0: watchlist PUT/DELETE document the event (shape unchanged) | additive |
| Core Flyway `V10__create_profile_engagement.sql` | schema + data backfill |
| Analytics Flyway `V9__create_profile_title_marks.sql` | schema |

RA06.2 (`docs/analytics-not-interested-ra06-2.md`) uses the same topic, migrations and projection for "not
interested".

## The event

`core.engagement.v1` carries `WatchlistItemAdded` and `WatchlistItemRemoved` (and RA06.2's `TitleHidden` /
`TitleUnhidden`). The payload is closed: `{accountId, profileId, contentId}`. The aggregate, and so the Kafka key, is
the profile.

| Rule | How Core keeps it |
| --- | --- |
| Only real changes are events | `INSERT .. ON CONFLICT DO NOTHING` / `DELETE` report the rows they changed; the event is appended only for 1. A repeated PUT or DELETE answers 204 and appends nothing. |
| Mutation and event commit together | `EngagementEvents.record` is `Propagation.MANDATORY`; the outbox row is written by `OutboxWriter` in the service's transaction. |
| One order per profile | `profile_engagement(profile_id, version)` is incremented by `INSERT .. ON CONFLICT DO UPDATE .. RETURNING` in the same transaction. Every list change runs under the account lock, so versions follow commit order and are never reused. The watchlist and the RA06.2 list share the counter. |
| Delivery order | The publisher already sends an aggregate's events in `aggregate_version` order (a parked predecessor blocks later ones). |

## Analytics

`InputTopic.ENGAGEMENT` (consumer group `analytics-engagement-v1`, listener `analytics-engagement`) goes through the
one `EventIntake`: strict decoder (closed payload, aggregate = `profileId` = Kafka key, closed type list), receipt and
projection in one transaction.

`profile_title_marks(profile_id, list, content_id)` keeps the latest applied change per profile, list (`WATCHLIST`,
`HIDDEN`) and title, with its version and whether the title is on the list.

| Case | Result |
| --- | --- |
| Higher version than stored | applied |
| Same or lower version (retry, redrive, replay, reordering) | `STALE`, nothing changes; a removal keeps its row (`present = false`), so an older add delivered later stays out |
| Same version, opposite presence | parked `EVENT_CONFLICT` (`ENGAGEMENT_VERSION_REUSED`) |
| Profile tombstoned | ignored; the `ProfileDeleted` tombstone deletes every row of the profile (`ProfileErasure`) under the profile's exclusive lock, and a writer takes the shared lock first |
| Profile stored under another account | parked `EVENT_CONFLICT` (`PROFILE_ACCOUNT_CHANGED`) |
| Profile not known yet | applied; a later tombstone erases it |

Freshness: the recommendations answer (`Projection.RECOMMENDATIONS`) now waits for a confirmed checkpoint on all four
topics. A topic that does not exist yet confirms on the first tick, as before.

RA06.1 stores the watchlist only; no ranking rule reads it yet (RA06.3–RA06.5).

## Bootstrap

Watchlist entries that predate the topic had no event. Core's V10 turns each existing entry into a
`WatchlistItemAdded` event at versions 1..n per profile, in the order the entries were added
(`added_at`, then `content_id`), with `occurred_at = added_at`, and sets the profile's counter to n. The outbox then
holds the complete history, so:

- the publisher sends those events to the live topic like any other;
- `GET /internal/v1/analytics/events/engagement` replays the topic from the outbox with the playback replay's order
  (`created_at`, `event_id`), cursor and limits (scope `analytics.bootstrap:read`);
- Analytics' bootstrap has a fourth source, `ENGAGEMENT`, run last (after the profile tombstones), each replayed event
  going through the same intake as a live record.

Why no state snapshot: a snapshot read at counter value S and a change at S+1 delivered live before it would need a
per-profile watermark to merge. Replaying events with their own versions needs nothing new: the receipt drops events
seen live, and "latest version wins" merges the rest in any order. An event committed after its replay position was
paged is still published live, exactly as for playback (RA02.4).

## Rollout

1. Stop every Core instance of an earlier version, then start this Core. V10 takes `SHARE MODE` on
   `watchlist_entries`, so no writer changes the table while it numbers, emits and counts in one statement; an old
   Core still running afterwards would change watchlists without events.
2. V10 queues one outbox event per existing watchlist entry. The publisher drains every topic in `created_at` order
   (10 events per `libra.integration.publisher-delay-ms`, 1 s by default), so catalog, playback and profile events created
   after the deployment wait behind the backfill: about 17 minutes for 10,000 entries. Lower the delay for the rollout
   if that matters.
3. Then deploy Analytics. With the bootstrap enabled it needs `/events/engagement`; against an older Core the
   `ENGAGEMENT` source fails with `CORE_STATUS`, retries with back-off, and recommendations stay "not ready". The gauge
   `libra.analytics.bootstrap.source.completed{source}` shows which source is missing.

## Review

Findings of the code-reviewer agent on the RA06.1–RA06.2 diff, and what was done:

| # | Finding | Handling |
| --- | --- | --- |
| R1 (High) | Unlimited hide/unhide or add/remove toggling writes permanent outbox rows and can starve the one publisher every topic shares | Real changes budgeted per account: 60 per 10 minutes (`EngagementEvents.MAX_CHANGES`, the identity rate limiter Review uses). Over it: 429 `RATE_LIMITED` with `Retry-After`, the transaction rolls back (no change, event or version). Repeated no-op requests are not counted. Test `realChangesAreBudgetedPerAccountAndARefusedChangeLeavesNothing`. |
| R2 | V10's events block the publisher queue for other topics while they drain | Documented under Rollout, step 2 |
| R3 | V10 read the table in two statements (events, then counters), so a concurrent writer could make them disagree | `LOCK TABLE watchlist_entries IN SHARE MODE` and one data-modifying statement: the counters are the maximum emitted versions. Old instances must stop first (Rollout, step 1). |
| R4 | Against an old Core the `ENGAGEMENT` source never completes and nothing says so | Per-source gauge `libra.analytics.bootstrap.source.completed`; tests `aCoreWithoutTheEngagementReplayLeavesOnlyThatSourceIncomplete`, `BootstrapRunnerTest` |
| R5 | `CatalogQueries.newestRecommendable(int)` became dead code | Removed |
| R6 | `JdbcCandidateStore.hidden` duplicated the engagement store's SQL, so the store's tested reader was not the one ranking used | Ranking reads through `EngagementStore.titles(.., HIDDEN)` |
| R7 | The RA06 runner required Playwright although it drives no browser | Preflight skipped for RA06 |
| R8 | No race of an add and a remove of the same title | Test `addAndRemoveOfTheSameTitleRacingLeaveEventsThatReplayToTheTable` (8 rounds: gap-free versions, the folded events equal the table) |

Kept as is: the Python driver gets the runner's environment like the M34/M36 drivers (it runs `docker compose exec`,
which interpolates the Compose files); it prints no environment value.

## Verification

Run on 2026-11-25 on one Windows workstation (Docker Desktop, PostgreSQL 18 and Kafka 4.3.1 in Testcontainers), one
integration class at a time, module by module. RA06.1 and RA06.2 share these suites.

| Suite | Lane | Tests | What it shows |
| --- | --- | --- | --- |
| `EngagementEventsIntegrationTest` (new) | Core, PostgreSQL, real HTTP | 9 | one event per real change, shared per-profile version, repeats and races emit nothing, hide rules, failures leave no event or counter change, cascade on profile deletion, CSRF, correlation ID |
| `EngagementBackfillMigrationIntegrationTest` (new) | Core, PostgreSQL | 1 | database held at V9, then V10: one event per entry, versions 1..n by (`added_at`, `content_id`) with ties, payloads, counters; the next add gets n+1 |
| `CommunityIntegrationTest` | Core | 14 | existing watchlist behaviour with the new signature |
| `AnalyticsBootstrapIntegrationTest` | Core | 7 | `/events/engagement`: only engagement rows, playback's order and cursor, bodies equal the publisher's, 401/403, limit and cursor 400 |
| `AnalyticsEventContractIntegrationTest` | Core | 3 | the four `engagement-*` producers equal Core's real outbox wire output |
| `InternalServiceSecurityIntegrationTest` / `InternalServiceSecurityAnalyticsTest` | Core | 6 / 4 | the new endpoint behind scope `analytics.bootstrap:read` |
| Analytics unit suite | Analytics | 494 | decoder (four types, closed payload, key/aggregate rules), every corpus fixture, bootstrap order and per-page progress, freshness with four topics |
| `EngagementStoreIntegrationTest` (new) | Analytics, PostgreSQL | 13 | every rule of the table above, plus tombstone-against-change lock races in both directions |
| `IngestionIntegrationTest` / `KafkaIngestionIntegrationTest` | Analytics | 26 / 8 | receipts on the new topic, duplicates, reused IDs, version-reuse rollback; the real listener applies a record and parks a malformed one with source topic `core.engagement.v1` |
| `AnalyticsPersistenceIntegrationTest` | Analytics | 9 | V9: four checkpoint rows, widened CHECKs still reject unknown values |
| `BootstrapIntegrationTest` | Analytics, stub Core | 7 | engagement pages applied; remove-before-add order; tombstoned profile leaves no row; replay meeting a newer live change |
| `OrderIndependenceIntegrationTest` / `FaultInjectionIntegrationTest` | Analytics | 4 / 1 | 10 engagement events added to the canonical stream; any order, duplication and restart converge, `profile_title_marks` included in the dump |
| `infra/ci` `test_analytics_contracts` | Python | 9 | the new schema is pinned (types, closed payload, SHA-256) and has valid and invalid fixtures |
| `infra/ci/check_contracts.py` | Python | — | PASS, `analytics-v1` 88 fixtures, `analytics-v2` 64 |

The review fixes added `BootstrapRunnerTest` (1), two cases to `EngagementEventsIntegrationTest` (now 11) and one to
`BootstrapTest`. The gate also needed four pinned numbers moved: the latest Core migration (`FoundationIntegrationTest`,
9 → 10), Analytics' migration and table lists and checkpoint count (`AnalyticsStartupIntegrationTest`), and the number of
unconfirmed topics (`StatisticsApiIntegrationTest`, 2 → 3).

### Mutants

`tmp/ra06/mutants.log`: 22/22 killed by a real test failure, each run against only the suites named for it.

| Core (11) | Analytics (11) |
| --- | --- |
| a repeated add emits; a repeated remove emits; hide without the publication check; the counter not incremented; the V2 lists keep hidden titles; the V1 list keeps them; the fallback keeps them; no change budget; the engagement replay reads the playback topic; V10 numbers newest first; the engagement route not allowed | equal version with opposite presence applied; no version rule (an old remove overrides); a tombstoned profile written; erasure keeps rows; ranking keeps hidden titles; undo decoded as present; the hidden read ignores presence; the hidden read ignores the account; ENGAGEMENT backfill gated by PLAYBACK; the engagement snapshot path is playback's; the decoder accepts an open payload |

### Gate

`infra/ci/verify-local.ps1 -Offline` on commit `c658f26` with the RA06 work uncommitted in the tree, 2026-11-26.
Evidence copies are in `tmp/ra06/gate/`.

| Step | Result |
| --- | --- |
| `infra/ci` failure-path tests | 122 tests OK |
| `./mvnw -o -B -ntp clean verify` (JDK 21.0.10, offline) | BUILD SUCCESS |
| `infra/ci/check_test_reports.py` | PASS: 165 suites, 1,520 tests, 0 failures, errors or skips |
| `infra/ci/check_contracts.py` | PASS: `analytics-v1` 88 fixtures, `analytics-v2` 64 |
| Compose template, Core packaged smoke, Media packaged smoke (ingress M29), `check_smoke_evidence.py` | PASS |

| Module | Unit suites / tests | Integration suites / tests |
| --- | --- | --- |
| core | 17 / 179 | 20 / 206 |
| media | 37 / 244 | 27 / 214 |
| recommendation-analytics | 40 / 496 | 24 / 181 |

The gate requires three more suites: `EngagementEventsIntegrationTest` and `EngagementBackfillMigrationIntegrationTest`
(Core) and `EngagementStoreIntegrationTest` (Analytics). The passing run was the fourth: the first stopped on the Core
migration pin, the third on the two Analytics pins above. The second failed in Media's `ScratchSpaceTest`
(`aKilledProcessReleasesItsLockAndTheNextInstanceReclaimsItsPartialCopy`), which RA06 does not touch: run alone it
failed 1 of 5 times. After `destroyForcibly` and `waitFor`, Windows does not always release the killed process's lock
and file at once, so the next instance cannot reclaim the partial copy yet. It is recorded here as a pre-existing
finding for a separate fix. Local deviations from CI: Windows 11 instead of ubuntu-26.04; FFmpeg 9.0.2 instead of the
pinned 8; Maven offline.

### Real stack

`infra/smoke/check-analytics-ra06.ps1` (the M29 runner with `-Milestone RA06`): the real `infra/compose.yaml` with Core,
Media, Kafka, PostgreSQL, SeaweedFS, the web image and Analytics built from the gate's JARs, Analytics' bootstrap enabled
with its own key, the RA03 seed, then `infra/smoke/analytics_ra06_engagement.py`. Evidence
`tmp/ra06/analytics-ra06.json` (`ANALYTICS_RA06_PASS`, 7 checks):

- the bootstrap completed all four sources against Core, the engagement replay included;
- watchlist PUT, PUT, DELETE, DELETE, PUT gave three events at versions 1, 2, 3;
- a hidden title left the personal and V1 lists in the next response, the other profile kept its list, a repeated hide
  emitted nothing;
- through the real topic, Analytics held WATCHLIST present at version 3 and HIDDEN present at version 4;
- one TitleUnhidden at version 5 reached Analytics and the title was recommended again;
- deleting the second profile cascaded its hidden list in Core and the tombstone erased its marks in Analytics;
- 6 engagement events processed, none parked.

The first run stopped in the driver itself (it read V2 list items as `{id}`; they are `{content, reason}`); the driver
was fixed and the second run passed. The disposable project's containers, volumes and images were removed.

## Limits

- The outbox is the history: if it is ever pruned, the engagement replay (like the playback replay) loses what was
  pruned.
- With the bootstrap enabled, an Analytics of this version needs a Core that serves `/events/engagement`: deploy Core
  first, or the `ENGAGEMENT` source stays incomplete and recommendations stay "not ready".
- V10 inserts one outbox row per existing watchlist entry in the migration's transaction and holds watchlist writers
  until it commits; the publication of those rows delays other topics (Rollout).
- Adding the outbox CHECK scans the whole outbox under an exclusive lock inside the migration's transaction.
- Version reuse is detected per profile, list and title only; a reused version on two different titles is applied.
- No ranking rule uses the watchlist yet.
- Media's `ScratchSpaceTest` is flaky on Windows (see Gate); not fixed in RA06.
