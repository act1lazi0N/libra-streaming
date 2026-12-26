# Analytics: Continue Watching and Discovery in One List (Milestone RA06.3)

Verification date: 2026-12-26.
Status: VERIFIED_LOCAL (one Windows workstation with Docker Desktop; the CI workflow was not run remotely).

## Scope

RA06.3 adds one list that holds both what the profile left unfinished and what it could discover. Core builds it: the
unfinished titles come from Core's own watch history, the discovery titles from Analytics' personal list (RA05.3).

Done condition (plan): the list stays useful when one group runs short of candidates; it is never padded with invalid
content.

| Change | Kind |
| --- | --- |
| `core-analytics.v1.json` 1.3.0 → 1.4.0: `GET /v1/profiles/{profileId}/recommendations/blended` and its schemas | additive |
| The V1 list, the four V2 lists, `/continue-watching`, Analytics and its contracts | unchanged |

No Flyway migration, no new setting, no new event. Only Core is deployed.

## API (Core)

`GET /v1/profiles/{profileId}/recommendations/blended?limit`, `limit` 1–20 (default 12). The account must be live and
own the profile (404 otherwise); an invalid limit is 400. Neither calls Analytics. The answer is `no-store`:

`{source, reason, blendVersion: "blend-v1", algorithmVersion, updatedAt, items: [{content, group, reason, resume}]}`

| `group` | `content` | `reason` | `resume` |
| --- | --- | --- | --- |
| `CONTINUE_WATCHING` | the movie or the series | null: the group is the reason | `{contentId, title, positionMs, durationMs, updatedAt}`: the movie itself, or the episode to resume |
| `DISCOVERY` | the movie or the series | `GENRE_INTEREST`, `POPULAR` or `NEWLY_PUBLISHED`, as RA05.3 defines them | null |

`source`, `reason`, `algorithmVersion` and `updatedAt` describe the discovery titles, with the meaning they have in the
personal list. Continue watching is always Core's own data. The list grants nothing: admission still decides the right
to play and the opening position.

## The two groups

**Unfinished titles** use the definition of `/continue-watching`: a position above zero and not finished (below 95%).
Episodes count as their series. A series appears once and resumes at its latest watched unfinished episode that can be
played now: published, under a published season and series, with READY media. If that episode is unpublished or its
media fails, the series resumes at the next latest one. Titles are ordered by their last accepted progress, newest first.

**Discovery titles** are Analytics' personal list, asked for 100 titles and checked exactly as in RA05.3. Core keeps
those it can still show, in Analytics' order and with its reasons, and leaves out every title the profile

- marked "not interested" (RA06.2);
- can resume, whether or not it found a place in the list. A series whose only unfinished episode cannot be played now has
  nothing to resume, so it can still be discovered through its other episodes;
- has finished: a movie, or a series of which every playable episode is finished. Analytics applies the same rule to the
  events it has processed. Core applies it to its own history, so a title finished a second ago does not come back as
  a discovery while its event is on the way, and the fallback follows the rule too.

A title therefore appears once and in one group. When Analytics is disabled, unavailable, slow (500 ms), invalid or
stale, or none of its titles is left, the discovery titles are Core's newest ones less the same three sets, labelled
`NEWLY_PUBLISHED`, and `source` is `FALLBACK` with the reason. The unfinished titles do not change.

Hiding a title, a series included, also removes it from this list's continue-watching group, because this is a
recommendation response. The profile's own `/continue-watching` keeps it.

Everything is read in the transaction that builds the response, after the HTTP call and under the account lock: a hide,
a progress report or a profile deletion that committed during the call is applied.

## Sharing the places (`BlendRules`)

1. Unfinished titles get at most 30% of the **requested** places, rounded down: 3 of 12, 6 of 20, none of 1–3.
2. Discovery takes the other places.
3. Places that discovery cannot fill go to further unfinished titles. This is the only way they pass 30%.
4. When both groups run out the list is shorter than asked. Nothing else is added.

The latest unfinished title is first and the others are spread evenly: with `n` places and `k` unfinished titles, the
`i`-th (from 0) stands at place `floor(i × n / k)`. Twelve places with both groups full are
`U D D D U D D D U D D D`.

`blendVersion` names these rules. It changes whenever the share or the order changes, so RA08 can tell lists apart. The
30% is therefore part of the version and not a setting.

## Verification

Run on one Windows workstation (Docker Desktop, PostgreSQL 18 in Testcontainers, a stub Analytics over real HTTP).

| Suite | Lane | Tests | What it shows |
| --- | --- | --- | --- |
| `BlendRulesTest` (new) | Core, unit | 18 | the share for every limit, the spread, both groups running short, and every combination of group sizes and limits against the four rules |
| `AnalyticsRecommendationListIntegrationTest` | Core, PostgreSQL, real HTTP | 27 (6 new) | the shape and order of the list; a series shown once with the episode to resume, and what happens when an episode or a season is unpublished or its media fails; finished, hidden and opened-only titles; a short group and no padding; every Analytics failure; a hide and a progress report committed during the HTTP call; 400, 401 and 404 before any call, and a profile deleted during it |
| `AnalyticsReadIntegrationTest` | Core, PostgreSQL, real HTTP | 13 | the V1 list is unchanged |
| `infra/ci/check_contracts.py` | Python | — | PASS with `core-analytics.v1.json` 1.4.0 |

An independent review (two reviewers and one verifier) reported four findings, all low, and no defect in the code. Two
asked for a test that hides a series whose episode is unfinished, and one for tests of the "every playable episode"
condition; both were added. One questioned a series whose only unfinished episode cannot be played; that behaviour is
intended and is now stated in the contract and above, and tested.

### Mutants

27 of 28 source mutants were killed by a real test failure (`tmp/ra063/mutants.log`, `mutants-extra.log`):

- sharing (5): 40% instead of 30%; rounded up; the reserved places ignored; missing places not filled; unfinished titles
  first instead of spread;
- groups (8): hidden titles kept in continue watching, or a hidden series kept through its episode; hidden, unfinished or
  finished titles discovered; the fallback without the exclusions, or absent when nothing is left; the newest titles
  without the exclusions;
- history (12): episodes not collapsed; the oldest episode or the oldest title first; resume without READY media or under
  an unpublished season; an opened or a finished title taken as unfinished; one finished episode finishing the series; an
  unpublished season, an unpublished episode or an unplayable one keeping it unfinished; finished movies ignored;
- access (2): the profile not checked before the call; no cap of 20 places in the controller and the service.

The survivor removed the cap from the service only. The controller holds the same cap, so the API still answered 400; the
last mutant above removes both.

### Gate

`infra/ci/verify-local.ps1 -Offline` on commit `55b27ef` with the RA06.3 work uncommitted in the tree, 2026-12-26.
Evidence copies are in `tmp/ra063/gate/`.

| Step | Result |
| --- | --- |
| `infra/ci` failure-path tests | 122 tests OK |
| `./mvnw -o -B -ntp clean verify` (JDK 21.0.10, offline) | BUILD SUCCESS |
| `infra/ci/check_test_reports.py` | PASS: 166 suites, 1,544 tests, 0 failures, errors or skips |
| `infra/ci/check_contracts.py` | PASS: `analytics-v1` 88 fixtures, `analytics-v2` 64 |
| Compose template, Core packaged smoke, Media packaged smoke (ingress M29), `check_smoke_evidence.py` | PASS |

| Module | Unit suites / tests | Integration suites / tests |
| --- | --- | --- |
| core | 18 / 197 | 20 / 212 |
| media | 37 / 244 | 27 / 214 |
| recommendation-analytics | 40 / 496 | 24 / 181 |

The first run passed. The gate needs no new required suite: it already fails when any test class in the source tree has no
report. Local deviations from CI: Windows 11 instead of ubuntu-26.04; FFmpeg 9.0.2 instead of the pinned 8; Maven offline.

### Real stack

`infra/smoke/check-analytics-ra06.ps1`, extended with the blended list: the real `infra/compose.yaml` built from the
gate's JARs, the RA03 seed (a free movie, a Premium movie, a series of two episodes) and real playback sessions. Evidence
`tmp/ra063/analytics-ra06.json` (`ANALYTICS_RA06_PASS`, 12 checks: the 7 of RA06.1–RA06.2 and these five):

- with nothing unfinished the list was Analytics' personal list, in its order;
- progress on a movie and on an episode put both in continue watching, the series with the episode to resume; the one
  title left was the only discovery and the list had three entries, not twelve;
- the movie, once finished, left both groups in the next response;
- hiding the unfinished series removed it at once and the undo restored it; Analytics later agreed that the movie was
  finished;
- with Analytics stopped, continue watching kept its place and resume point, and discovery fell back to Core's newest
  titles without the finished movie.

## Limits

- No web UI: Home still shows the RA03.4 continue-watching row and the RA05.3 rows. The cards, their actions and the play
  target of a discovery series are RA06.4.
- "Unfinished" means started and not finished. A series whose last watched episode is finished and whose next one was
  not started is not in continue watching. It can still be discovered.
- A Premium title stays in the list, with its tier, after the account's Premium ends. Playing it answers
  `PREMIUM_REQUIRED`, as in `/continue-watching` and every recommendation list.
- Discovery is filtered from Analytics' first 100 titles. If the profile hid, started or finished most of them, the
  group can be short although the catalog holds more.
- One request reads all hidden and started titles of the profile, without a cap. For a synthetic profile that started all
  22,000 movies and episodes of a catalog with 25,000 rows, each of the two queries took 40–65 ms on a workstation
  PostgreSQL 18, with sequential scans.
- Several statements read the response's data. Only the account's own writes are serialized with them: a title
  published or unpublished between two of them can be missing from one response.
- Local evidence only; the CI workflow was not run remotely.
