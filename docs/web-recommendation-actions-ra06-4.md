# Web: Watchlist, Feedback and Recommendation Cards (Milestone RA06.4)

Verification dates: 2026-12-26 and 2026-12-27.
Status: VERIFIED_LOCAL (one Windows workstation with Docker Desktop; the CI workflow was not run remotely).

## Scope

RA06.4 puts the lists of [RA06.1](analytics-watchlist-events-ra06-1.md) and
[RA06.2](analytics-not-interested-ra06-2.md) and the blended list of
[RA06.3](analytics-blended-recommendations-ra06-3.md) on the web. A card says where its title comes from and why, and
offers to play it, save it or hide it. Core says which episode a series plays.

Done condition (plan): every action has a clear pending and error state; continue watching opens at the right progress;
after a profile switch the page shows the new profile's data.

| Change | Kind |
| --- | --- |
| `core-analytics.v1.json` 1.4.0 → 1.5.0: `play` on every item of the four V2 lists and of the blended list | additive |
| The V1 list, `/continue-watching`, `/next-episode`, the watchlist and hidden-title endpoints, Analytics | unchanged |

No Flyway migration, no new setting, no new event. Core must be deployed before the web application, which reads `play`.

## Play target (Core)

`play` is `{contentId, title, positionMs}`: the movie itself or one episode of the series, with its own title. The
position is the one Core accepted last while the item is unfinished, otherwise 0, the start. The first rule that finds
an episode that can be played now wins (`PlayTargetRules`):

1. the unfinished episode watched last;
2. the next episode not finished after the one finished last. The finished one marks the place even when it is no longer
   published or its media failed;
3. the first episode not finished;
4. the first episode: the whole series is finished and starts again.

Episodes are taken in viewing order, by season and then by episode. "Unfinished" is the definition of continue watching:
an episode that was only opened has not been started. A continue-watching item of the blended list plays its resume
point. A title that loses its last playable item while the answer is being built is left out of it.

The target names an item and grants nothing. It ignores the access tier: a free viewer's card can name a Premium
episode, and admission refuses it with `PREMIUM_REQUIRED`. The player's `next-episode` differs on purpose: it plays on
without being asked and therefore skips what the account may not watch. It does not look at the history either: it takes
the episode after the current one even when that one is finished.

One query reads the items of all titles of a V2 list, or of the blended list's discoveries, in the transaction and under
the account lock of the list. Continue-watching titles use the resume point already read there.

## Web

**Home** shows Core's blended list as "Dành cho bạn" where it showed the personal list, then the popular and new rows.
"Tiếp tục xem" stays above them: it lists up to 20 unfinished items, while the blended list reserves at most 30% of its
places for unfinished titles. An unfinished title can therefore be in both.

**A card** shows the source (`Lịch sử xem`, `Gợi ý`, or `Danh mục` when Analytics could not answer), the reason, the
episode when it is not the title itself and the tier. A card from the history also shows the progress; in the other rows
an unfinished title only says "Xem tiếp". Its actions are:

- "Xem ngay" or "Xem tiếp", which opens the watch page of `play.contentId`. Admission decides the right to play and the
  opening position; the card only announces them;
- "+ Lưu" / "✓ Đã lưu" for the watchlist;
- "Không quan tâm". Once Core confirmed it, the title's cards in every recommendation row give their place to "Đã ẩn …
  khỏi gợi ý" with "Hoàn tác", which puts them back. "Tiếp tục xem" is not a recommendation and keeps the title.

**"Danh sách của tôi"** (`/my-list`, linked in the header) lists the profile's watchlist and its hidden titles. A title
taken off keeps its place with "Hoàn tác" until the page is opened again. A title's own page has the same two actions.

**State.** `EngagementStore` holds the two lists of one profile for the tab:

- Nothing is shown as done before Core confirmed it. Until then the button says what is being done and ignores further
  clicks, on every card of that title.
- A refused change leaves the state as it was. The reason stands beside the control that was used (429 with the minutes
  to wait, 404, 401, or "try again"). It goes away when the control is used again or when a later change of the title on
  the same list succeeds, wherever it was made. Both requests are idempotent, so trying again is safe even if only the
  answer was lost.
- Answers can arrive out of order. A change confirmed after a list was asked for wins over that list's answer; an answer
  asked for later wins over the change.
- "Danh sách của tôi" never calls a list empty after a read that failed, also when an earlier read had succeeded: it
  keeps the titles it knows, says that the list could not be read and offers "Thử lại". Titles can still be saved or
  hidden meanwhile.
- A profile switch or a sign-out starts an empty store in the same render. A change still on its way is completed for
  the profile it was made for, and nothing of it reaches the new profile's page.
- After hiding or undoing, the focus moves to the button that replaced the pressed one, unless the viewer has moved on.

The recommendation rows read the watchlist whole, in pages of 100 up to Core's last offset (10,000), to say "saved" for
sure. If it could not be read, the cards offer "+ Lưu" also for a title that is saved already, which changes nothing in
Core. Only the title's own page says so.

## Verification

Run on one Windows workstation (Docker Desktop, PostgreSQL 18 in Testcontainers, a stub Analytics over real HTTP,
installed Google Chrome).

| Suite | Lane | Tests | What it shows |
| --- | --- | --- | --- |
| `PlayTargetRulesTest` (new) | Core, unit | 37 | 29 histories of a series against the four rules; movies; nothing playable; the tie-break of the history query |
| `AnalyticsRecommendationListIntegrationTest` | Core, PostgreSQL, real HTTP | 32 (5 new) | every V2 list, the blended list and both fallbacks name the item, its title and its position; viewing order against the order of creation; an episode or a season unpublished, a draft, failed media; a finished episode that marks the place after it was unpublished; a Premium target that admission refuses; the other profile's own target |
| `store.test.ts` (new) | web, `node --test` | 18 | reading in pages, joined and failed reads, pending and refused changes, the order of answers, lists that miss an addition, error texts |
| `lists.test.ts` | web, `node --test` | 8 | paths, sources, reasons and play targets of the cards; unknown reasons are never shown |
| all web unit tests | web, `node --test` | 236 | pass, with `tsc`, ESLint and `next build` clean |
| `infra/ci/check_contracts.py` | Python | — | PASS with `core-analytics.v1.json` 1.5.0 |

An independent review (three reviewers and one verifier, reading only) reported 17 findings, one of them twice. The
verifier confirmed all but one, which belongs to RA06.5 (see Limits), and found one more in a fix. All confirmed
findings were fixed except one, the older refresh race that made RA03 test 2 fail in the first browser run (see Limits):

- web: "Danh sách của tôi" said that nothing was saved right after the first title was, and kept saying so if the list
  could not be read again; hiding a title took the focus from a viewer who had moved on; an error stayed beside a change
  that had since succeeded from another card; the page waited forever when the profiles could not be read; the saved
  button's name did not contain its visible words;
- tests: the check for the other profile could not fail; the third rule and the unpublished episode that marks the place
  were not covered; the browser suite compared two answers that Analytics could change in between, looked for a title in
  rows that could not hold it, and claimed two things it did not check. These tests were corrected and extended.

Before the last browser run every claim of this document was compared with the code and the evidence by three more
readers. They found wordings that said too much, all corrected here, and one defect: when "Danh sách của tôi" had been
read once and reading it again failed, an empty list was still called empty. It was fixed and added to test 35.

### Mutants

68 of 70 source mutants were killed (`tmp/ra064/mutants-*.log`):

- play target rules (15 of 16): rules 1, 3 and 4 dropped; rules 1 and 2 applied to items that cannot be played; the
  wrong end of each order; one too early or too late after the place; the tie-break changed in two ways;
- Core's query and answers (15 of 16): media, publication, season and profile conditions; the order of seasons and
  episodes; positions of finished and unfinished items; titles and targets in each group;
- web, `store.ts` and `lists.ts` (38 of 38, four of them by the time limit): the order of answers, optimistic or lost
  changes, double requests, paging, joined and failed reads, error texts, sources, reasons and targets. The React
  components were not mutated; the browser suite covers them.

Core's mutants ran twice. In the first run (`mutants-core.log`, 13 of 15) an unpublished episode could count as playable
without a test failing. The test was extended and killed it in the second run (`mutants-core-extra.log`), which also
added the reversed order.

Of the two survivors, one changes nothing: offering the finished episode itself again is undone by the next condition,
which drops finished ones. The other is not caught by the tests: without the episode in `ORDER BY`, PostgreSQL still
returned the episodes in order, probably from the unique index on season and ordinal, which SQL does not promise. With
the order reversed the mutant was killed.

### Gate

`infra/ci/verify-local.ps1 -Offline` on commit `0d5677e` with the RA06.4 work uncommitted in the tree, 2026-12-26.
Evidence copies are in `tmp/ra064/gate/`.

| Step | Result |
| --- | --- |
| `infra/ci` failure-path tests | 122 tests OK |
| `./mvnw -o -B -ntp clean verify` (JDK 21.0.10, offline) | BUILD SUCCESS |
| `infra/ci/check_test_reports.py` | PASS: 167 suites, 1,586 tests, 0 failures, errors or skips |
| `infra/ci/check_contracts.py` | PASS: `analytics-v1` 88 fixtures, `analytics-v2` 64 |
| Compose template, Core packaged smoke, Media packaged smoke (ingress M29), `check_smoke_evidence.py` | PASS |

| Module | Unit suites / tests | Integration suites / tests |
| --- | --- | --- |
| core | 19 / 234 | 20 / 217 |
| media | 37 / 244 | 27 / 214 |
| recommendation-analytics | 40 / 496 | 24 / 181 |

After the gate only the web changed (`ProfileList.tsx` and the browser suite), which the gate does not build. The web
checks and the browser run below are of the final tree. The gate needs no new required suite. Local deviations from CI:
Windows 11 instead of ubuntu-26.04; FFmpeg 9.0.2 instead of the pinned 8; Maven offline.

### Real stack, browser

`infra/smoke/check-web-ra06.ps1` (`check-media-m29.ps1 -Milestone RA06-WEB`) runs the RA03, RA04 and RA05 suites and
then `web/e2e/ra06` on one disposable stack: the real web image, Core, Media with real HLS, Analytics, Kafka and
PostgreSQL behind the repository's Nginx. What the page shows is compared with Core's own answers. Evidence:
`web-ra03.json` to `web-ra06.json`, copies in `tmp/ra064/browser/`.

| Test | What it shows |
| --- | --- |
| 30 | for a profile without history the "Dành cho bạn" row equals Core's blended list (titles, order, source, reason, play target); the series' card names and opens its first episode |
| 31 | the unfinished series leads the list and its card names the episode with its progress; it resumes within 2.5 s of the position accepted last; once that episode is finished the card names the second one, which plays from the start |
| 32 | saving is pending while the request is held for 2 s, and Core has nothing yet; two clicks make one PUT; the other row, the title's page and "Danh sách của tôi" agree with Core; removing and undoing there |
| 33 | hiding a title that is in all three rows replaces its cards; the undo has the focus and puts the card back in its place; the search keeps the focus when the viewer moved on; Core leaves the title out when Home is opened again; undo on its page and in the list; the watchlist does not change |
| 34 | a save of profile B, held for 4 s over a switch to A, is confirmed for B and never shown for A; no other request names B after it; back on B it is there |
| 35 | MOCKED: a 503 and a 429 are explained on the card that caused them and leave the state as it was; trying again succeeds; lists and profiles that cannot be read say so, never "empty", also when an earlier read had succeeded, and are read on retry; a title can be saved meanwhile |

RA05 tests 25, 27, 28 and 29 follow the new Home (see [RA05.4](analytics-recommendation-hardening-ra05-4.md)).

Runs: the first one, on 2026-12-26, failed in RA03 test 2 (33 passed, 1 failed, 1 not run) because of the refresh race
described in Limits. The next three passed 35 of 35 (RA03 18, RA04 6, RA05 5, RA06 6): on 2026-12-26 before the gate,
and on 2026-12-27 with the gate's JARs, before and after the last web fix. The evidence is that of the last run (3.3 minutes
of tests). The disposable stack left no container, image or volume behind.

### Real stack, Analytics stopped

`infra/smoke/check-analytics-ra06.ps1`, extended with play targets (`ANALYTICS_RA06_PASS`, 14 checks, 2026-12-27, copy
in `tmp/ra064/analytics-ra06.json`): a series never watched named its first episode; unfinished titles named the item
watched and Core's accepted position; the first episode was finished while Analytics was stopped, and the series named
the second one in the next response.

## Limits

- The page of a series has no play button of its own; its episodes are listed as before. The card on Home knows the
  episode, the title page does not ask for it.
- The two lists are kept per tab. Another tab learns of a change when it opens a page that reads the list.
- A watchlist longer than 100 titles is read in several pages. A title removed meanwhile can shift another one between
  two pages, which then misses until the list is read again. Concurrent changes, late events and an Analytics outage
  during them are RA06.5.
- Saving a title does not change the ranking yet; Analytics only stores it.
- Recommendations stay in the row's order until Home is opened again: a title saved or hidden does not bring in others.
- Two tabs that reload at the same moment without an access cookie sometimes refresh the session twice instead of once
  (7 of 80 rounds of RA03 test 2's scenario against a stub Core). Both refreshes succeed and the session stays. The
  likely cause, read from the code and not measured, is in the session client of RA03.1: after waiting for the lock a
  tab reads `localStorage`, which the other tab's write may not have reached yet. RA06.4 did not change it. It made
  the first browser run above fail.
- Local evidence only; the CI workflow was not run remotely.
