import { expect, test, type Browser, type BrowserContext, type Page } from "@playwright/test";
import {
  Traffic, apiSession, loginThroughUi, newContext, poll, premiumProfiles, problem, seed, sleep, switchProfile, ui,
  videoState, waitPlaying, type Api,
} from "../ra03/support";
import { recordRa06Pass, resetRa06Ledger, writeRa06EvidenceWhenComplete } from "./support";

// RA06.4: Home's blended row and the cards' actions, the watchlist and "not interested" with their pending, error and
// undo states, and the profile switch, on the real stack. What the page shows is compared with Core's own answers.
// The second profile of premium_viewer_2 starts without history or lists. Test 35 is MOCKED (named).

test.describe.configure({ mode: "serial" });
test.setTimeout(240_000);

type Play = { contentId: string; title: string; positionMs: number };
type Item = { content: { id: string }; group: string; reason: string | null; resume: (Play & { durationMs: number }) | null; play: Play };
type Blend = { source: string; items: Item[] };

// One UI and one API login for the whole file (see the budget table in ../ra03/support.ts).
let shared: { context: BrowserContext; page: Page; traffic: Traffic; api: Api; a: string; b: string } | null = null;

async function session(browser: Browser) {
  if (!shared) {
    const account = seed().viewers.premium_viewer_2;
    const { a, b } = premiumProfiles("premium_viewer_2");
    const context = await newContext(browser);
    const page = await context.newPage();
    const traffic = new Traffic();
    traffic.attach(page);
    await loginThroughUi(page, account, b.id);
    shared = { context, page, traffic, api: await apiSession(browser, account.email, account.password), a: a.id, b: b.id };
  }
  return shared;
}

test.beforeAll(() => resetRa06Ledger());
test.afterAll(async ({ browser }) => {
  await shared?.api.dispose();
  await shared?.context.close();
  writeRa06EvidenceWhenComplete(browser.version());
});

async function blend(api: Api, profileId: string): Promise<Blend> {
  const answer = await api.get(`/profiles/${profileId}/recommendations/blended?limit=12`);
  expect(answer.status, "blended list").toBe(200);
  return answer.body as Blend;
}

async function listed(api: Api, profileId: string, list: "watchlist" | "hidden-titles"): Promise<string[]> {
  const answer = await api.get(`/profiles/${profileId}/${list}?limit=100`);
  expect(answer.status, list).toBe(200);
  return (answer.body as { contentId: string }[]).map((entry) => entry.contentId);
}

const row = (page: Page, name: string) => page.getByTestId(`rec-row-${name}`);
const card = (page: Page, name: string, id: string) =>
  row(page, name).locator(`[data-testid="rec-card"][data-content-id="${id}"]`);

/** The blended row as the page shows it, and the same facts as Core states them. */
async function shown(page: Page) {
  return row(page, "blended").getByTestId("rec-card").evaluateAll((cards) => cards.map((element) => {
    const progress = element.querySelector('[data-testid="rec-progress"]');
    return [element.getAttribute("data-content-id"), element.getAttribute("data-source"), element.getAttribute("data-reason"),
      element.getAttribute("data-play-id"), element.querySelector('[data-testid="rec-play"]')?.getAttribute("href"),
      element.querySelector('[data-testid="rec-play"]')?.textContent, progress?.getAttribute("aria-valuenow") ?? null];
  }));
}
function expectedCards(list: Blend) {
  return list.items.map(({ content, group, reason, resume, play }) => [content.id,
    group === "CONTINUE_WATCHING" ? "HISTORY" : list.source === "ANALYTICS" ? "ANALYTICS" : "CATALOG", reason,
    play.contentId, `/watch/${play.contentId}`, play.positionMs > 0 ? "Xem tiếp" : "Xem ngay",
    resume ? String(Math.round((resume.positionMs / resume.durationMs) * 100)) : null]);
}

/**
 * Opens Home anew, with the answers of its three rows in, and compares the blended row with Core's own answer. The last
 * playback report can reach Analytics between the two requests and change a reason: then both are made again.
 */
async function homeShowsCoresBlend(page: Page, api: Api, profileId: string): Promise<Blend> {
  let difference = "";
  return poll(async () => {
    const answers = ["blended", "lists/popular", "lists/new"].map((path) =>
      page.waitForResponse((response) => response.url().includes(`/recommendations/${path}`)));
    await page.goto("/");
    await Promise.all(answers.map(async (answer) => (await answer).finished()));
    await ui(row(page, "blended")).toBeVisible();
    await ui(row(page, "new")).toBeVisible();
    const expected = await blend(api, profileId);
    const [actual, wanted] = [JSON.stringify(await shown(page)), JSON.stringify(expectedCards(expected))];
    difference = `${actual} against ${wanted}`;
    return actual === wanted ? expected : null;
  }, () => `The blended row differs from Core's list: ${difference}`, 30);
}

async function acceptedPause(page: Page, traffic: Traffic, mark: number) {
  await page.evaluate(() => document.querySelector<HTMLVideoElement>('[data-testid="video"]')?.pause());
  const paused = await poll(async () => {
    await traffic.settle();
    return traffic.accepted(mark).filter((e) => e.req?.state === "PAUSED").pop() ?? null;
  }, "The PAUSED report was not accepted", 30);
  return paused.res?.positionMs ?? 0;
}

let stoppedAtMs = 0;

test("30 home shows Core's blended list with sources and reasons, and a series plays the episode Core chose", async ({ browser }) => {
  const { series, episode_1: one, hidden_movie: unpublished } = seed().contents;
  const { page, traffic, api, b } = await session(browser);
  await poll(async () => (await blend(api, b)).source === "ANALYTICS", "Analytics never answered for the new profile", 180, 3000);
  const expected = await homeShowsCoresBlend(page, api, b);
  expect(expected.items.every((item) => item.group === "DISCOVERY")).toBe(true);
  expect(expected.items.map((item) => item.content.id)).not.toContain(unpublished.id);
  const chosen = expected.items.find((item) => item.content.id === series.id);
  expect(chosen?.play.contentId, "Core's target for a series never watched").toBe(one.id);
  const seriesCard = card(page, "blended", series.id);
  await ui(seriesCard.getByTestId("rec-source")).toHaveText("Gợi ý");
  await ui(seriesCard.getByTestId("rec-episode")).toHaveText(one.title);

  const mark = traffic.mark();
  await seriesCard.getByTestId("rec-play").click();
  await page.waitForURL(`**/watch/${one.id}`);
  await waitPlaying(page, 4);
  stoppedAtMs = await acceptedPause(page, traffic, mark);
  expect(stoppedAtMs).toBeGreaterThan(3_000);
  expect(traffic.admissions(mark).map((e) => e.status)).toEqual([201]);
  recordRa06Pass(30, "for a profile without history the blended row equals Core's list (titles, order, source, reason and "
    + "play target); the series' card named and opened its first episode, which played after one admission");
});

test("31 continue watching opens the accepted position, and a finished episode hands over to the next one", async ({ browser }) => {
  const { series, episode_1: one, episode_2: two } = seed().contents;
  const { page, traffic, api, b } = await session(browser);
  const unfinished = await homeShowsCoresBlend(page, api, b);
  expect(unfinished.items[0].content.id, "the unfinished series leads the list").toBe(series.id);
  expect(unfinished.items[0].group).toBe("CONTINUE_WATCHING");
  expect(unfinished.items[0].play).toEqual({ contentId: one.id, title: one.title, positionMs: stoppedAtMs });
  const seriesCard = card(page, "blended", series.id);
  await ui(seriesCard.getByTestId("rec-source")).toHaveText("Lịch sử xem");
  await ui(seriesCard.getByTestId("rec-episode")).toHaveText(one.title);
  const mark = traffic.mark();
  await seriesCard.getByTestId("rec-play").click();
  await page.waitForURL(`**/watch/${one.id}`);
  await ui(page.getByTestId("resume-from")).toBeVisible();
  const started = await waitPlaying(page, 0.2);
  expect(Math.abs(started.t - stoppedAtMs / 1000), "start against the accepted position (s)").toBeLessThanOrEqual(2.5);

  await page.evaluate(() => {
    const video = document.querySelector<HTMLVideoElement>('[data-testid="video"]');
    if (video) {
      video.currentTime = Math.max(0, video.duration - 1.2);
    }
  });
  await ui(page.getByTestId("next-episode")).toBeVisible();
  await page.getByTestId("next-episode-cancel").click();
  const handedOver = await homeShowsCoresBlend(page, api, b);
  const next = handedOver.items.find((item) => item.content.id === series.id);
  expect(next?.group, "a series with nothing to resume is a discovery").toBe("DISCOVERY");
  expect(next?.play).toEqual({ contentId: two.id, title: two.title, positionMs: 0 });
  await ui(seriesCard.getByTestId("rec-episode")).toHaveText(two.title);
  await seriesCard.getByTestId("rec-play").click();
  await page.waitForURL(`**/watch/${two.id}`);
  await waitPlaying(page, 1);
  await expect(page.getByTestId("resume-from")).toHaveCount(0);
  await traffic.settle();
  expect(traffic.admissions(mark).map((e) => e.status)).toEqual([201, 201]);
  expect(await videoState(page)).not.toBeNull();
  recordRa06Pass(31, "the unfinished series led the list with its episode and progress; the card resumed within 2.5 s of the "
    + "last accepted position; once that episode was finished the card named the second one, which played from the start");
});

test("32 saving is pending until Core confirms, and every page shows the same state", async ({ browser }) => {
  const { premium_movie: movie } = seed().contents;
  const { page, traffic, api, b } = await session(browser);
  await homeShowsCoresBlend(page, api, b);
  const button = card(page, "blended", movie.id).getByTestId("watchlist-button");
  await ui(button).toHaveText("+ Lưu");
  await ui(button).toHaveAttribute("aria-disabled", "false");
  await page.route(`**/api/core/v1/profiles/${b}/watchlist/${movie.id}`, async (route) => {
    await sleep(2_000);
    await route.continue();
  });
  const mark = traffic.mark();
  await button.click();
  await ui(button).toHaveText("Đang lưu...");
  await ui(button).toHaveAttribute("aria-disabled", "true");
  await ui(button).toHaveAttribute("data-present", "false");
  await button.click({ force: true }); // a second click while the first one is on its way
  expect(await listed(api, b, "watchlist"), "nothing is saved while the request is held").toEqual([]);
  await ui(button).toHaveText("✓ Đã lưu");
  await page.unrouteAll({ behavior: "wait" });
  const puts = traffic.since(mark).filter((e) => e.method === "PUT");
  expect(puts.map((e) => [e.template, e.status])).toEqual([["/api/core/v1/profiles/{id}/watchlist/{id}", 204]]);
  expect(await listed(api, b, "watchlist")).toEqual([movie.id]);
  // The same title in another row, on its own page and in the profile's list.
  await ui(card(page, "new", movie.id).getByTestId("watchlist-button")).toHaveText("✓ Đã lưu");
  await card(page, "new", movie.id).getByTestId("rec-title").click();
  await page.waitForURL(`**/title/${movie.id}`);
  await ui(page.getByTestId("title-actions").getByTestId("watchlist-button")).toHaveText("✓ Đã lưu");
  await page.getByTestId("header-my-list").click();
  const entry = page.getByTestId("list-watchlist").locator(`[data-testid="list-entry"][data-content-id="${movie.id}"]`);
  await ui(entry).toHaveAttribute("data-present", "true");
  await ui(page.getByTestId("list-empty-hidden-titles")).toBeVisible();
  await entry.getByTestId("list-toggle").click();
  await ui(entry).toHaveAttribute("data-present", "false");
  await ui(entry.getByTestId("list-toggle")).toHaveText("Hoàn tác");
  expect(await listed(api, b, "watchlist")).toEqual([]);
  await entry.getByTestId("list-toggle").click();
  await ui(entry).toHaveAttribute("data-present", "true");
  expect(await listed(api, b, "watchlist")).toEqual([movie.id]);
  recordRa06Pass(32, "saving from a card showed a busy button and nothing as saved until Core answered, and two clicks made one "
    + "PUT; the other row, the title's page and the profile's list then agreed with Core; removing there and the undo did too",
  { delayed: ["RA06 test 32: PUT of one watchlist entry held 2 s before reaching Core"] });
});

test("33 not interested takes a title out of every row at once, and both undos bring it back", async ({ browser }) => {
  // The free movie is the one title that is in all three rows.
  const { free_movie: movie, premium_movie: saved } = seed().contents;
  const { page, api, b } = await session(browser);
  const before = await homeShowsCoresBlend(page, api, b);
  const place = before.items.findIndex((item) => item.content.id === movie.id);
  for (const name of ["blended", "popular", "new"]) {
    await ui(card(page, name, movie.id)).toBeVisible();
  }
  await card(page, "blended", movie.id).getByTestId("rec-hide").click();
  const placeholder = row(page, "blended").locator(`[data-testid="rec-hidden"][data-content-id="${movie.id}"]`);
  await ui(placeholder).toBeVisible();
  await ui(placeholder.getByTestId("rec-undo")).toBeFocused();
  for (const name of ["blended", "popular", "new"]) {
    await expect(card(page, name, movie.id), name).toHaveCount(0);
  }
  expect(await listed(api, b, "hidden-titles")).toEqual([movie.id]);
  // Undo in place: the card is where it was and the watchlist was never touched.
  await placeholder.getByTestId("rec-undo").click();
  await ui(card(page, "blended", movie.id)).toBeVisible();
  await ui(card(page, "blended", movie.id).getByTestId("rec-hide")).toBeFocused();
  expect((await shown(page)).findIndex((item) => item[0] === movie.id)).toBe(place);
  expect(await listed(api, b, "hidden-titles")).toEqual([]);
  expect(await listed(api, b, "watchlist")).toEqual([saved.id]);

  // Hidden again from another row while the viewer goes on to the search: the focus stays where they are.
  await page.route(`**/hidden-titles/${movie.id}`, async (route) => {
    await sleep(1_000);
    await route.continue();
  });
  await card(page, "new", movie.id).getByTestId("rec-hide").click();
  await ui(card(page, "blended", movie.id).getByTestId("rec-hide")).toHaveText("Đang ẩn...");
  await page.getByTestId("catalog-search").focus();
  await ui(placeholder).toBeVisible();
  await expect(page.getByTestId("catalog-search")).toBeFocused();
  await page.unrouteAll({ behavior: "wait" });
  // The page opened anew: Core leaves the title out, and its own page says so and can undo it.
  await homeShowsCoresBlend(page, api, b);
  for (const name of ["blended", "popular", "new"]) {
    await expect(card(page, name, movie.id), name).toHaveCount(0);
  }
  await expect(page.getByTestId("rec-hidden")).toHaveCount(0);
  await page.goto(`/title/${movie.id}`);
  await ui(page.getByTestId("title-hidden")).toBeVisible();
  const hide = page.getByTestId("hide-button");
  await ui(hide).toHaveAttribute("aria-pressed", "true");
  await hide.click();
  await ui(hide).toHaveAttribute("aria-pressed", "false");
  await expect(page.getByTestId("title-hidden")).toHaveCount(0);
  expect(await listed(api, b, "hidden-titles")).toEqual([]);
  await hide.click();
  await ui(hide).toHaveAttribute("aria-pressed", "true");
  await page.getByTestId("header-my-list").click();
  const entry = page.getByTestId("list-hidden-titles").locator(`[data-testid="list-entry"][data-content-id="${movie.id}"]`);
  await entry.getByTestId("list-toggle").click();
  await ui(entry).toHaveAttribute("data-present", "false");
  expect(await listed(api, b, "hidden-titles")).toEqual([]);
  // Analytics leaves a hidden title out as well, until the undo's event has reached it.
  await poll(async () => (await blend(api, b)).items.some((item) => item.content.id === movie.id),
    "The title never came back to Core's list", 120, 2000);
  await homeShowsCoresBlend(page, api, b);
  await ui(card(page, "blended", movie.id)).toBeVisible();
  recordRa06Pass(33, "hiding a title that was in all three rows replaced its cards with an undo that took the focus; the undo "
    + "restored the card in its place; hidden again, it did not take the focus from the search, and the title was in no row "
    + "after reopening Home; its own page and the profile's list both undid it, and Core listed it again; the watchlist never "
    + "changed", { delayed: ["RA06 test 33: PUT of one hidden title held 1 s before reaching Core"] });
});

test("34 a profile switch replaces every state, and a change on its way stays with its own profile", async ({ browser }) => {
  const { free_movie: movie, premium_movie: saved } = seed().contents;
  const { page, traffic, api, a, b } = await session(browser);
  await homeShowsCoresBlend(page, api, b);
  await ui(card(page, "blended", saved.id).getByTestId("watchlist-button")).toHaveText("✓ Đã lưu");
  await page.route(`**/api/core/v1/profiles/${b}/watchlist/${movie.id}`, async (route) => {
    await sleep(4_000);
    await route.continue();
  });
  const mark = traffic.mark();
  await card(page, "new", movie.id).getByTestId("watchlist-button").click();
  await ui(card(page, "new", movie.id).getByTestId("watchlist-button")).toHaveText("Đang lưu...");
  await switchProfile(page, a);
  await ui(row(page, "new")).toBeVisible();
  const buttons = row(page, "new").getByTestId("watchlist-button");
  await ui(buttons.first()).toHaveAttribute("aria-disabled", "false");
  const deadline = Date.now() + 6_000;
  while (Date.now() < deadline) {
    expect(new Set(await buttons.allTextContents()), "profile A saved nothing").toEqual(new Set(["+ Lưu"]));
    await sleep(100);
  }
  await page.unrouteAll({ behavior: "wait" });
  const put = traffic.since(mark).filter((e) => e.method === "PUT");
  expect(put.map((e) => [e.ids[0] === b, e.status])).toEqual([[true, 204]]);
  // From before the switch on: the held PUT is the only request that names B.
  expect(traffic.since(mark).filter((e) => e.method !== "PUT" && e.template.includes("/profiles/{id}/") && e.ids[0] === b)
    .map((e) => e.template), "requests for B since its save").toEqual([]);
  expect(await listed(api, a, "watchlist")).toEqual([]);
  expect((await listed(api, b, "watchlist")).sort()).toEqual([movie.id, saved.id].sort());
  await homeShowsCoresBlend(page, api, a);
  await page.getByTestId("header-my-list").click();
  await ui(page.getByTestId("list-empty-watchlist")).toBeVisible();
  // Back to B: its own lists again, the late change included.
  await switchProfile(page, b);
  await ui(card(page, "new", movie.id).getByTestId("watchlist-button")).toHaveText("✓ Đã lưu");
  await ui(card(page, "new", saved.id).getByTestId("watchlist-button")).toHaveText("✓ Đã lưu");
  recordRa06Pass(34, "profile B's save, held 4 s, was confirmed for B after the switch to A and never shown for A; A's Home and "
    + "list were A's own, no request named B after the switch, and back on B both saved titles were there",
  { delayed: ["RA06 test 34: PUT of one watchlist entry of profile B held 4 s before reaching Core"] });
});

test("35 MOCKED: a refused change says why, keeps the state and can be tried again", async ({ browser }) => {
  const { premium_movie: movie } = seed().contents;
  const { page, api, b } = await session(browser);
  await homeShowsCoresBlend(page, api, b);
  const target = card(page, "blended", movie.id);
  const watchlist = target.getByTestId("watchlist-button");
  const error = target.getByTestId("engagement-error");
  await ui(watchlist).toHaveText("✓ Đã lưu");
  const answer = (status: number, title: string, code: string, headers: Record<string, string> = {}) =>
    ({ status, contentType: "application/problem+json", body: problem(status, title, code), headers });
  await page.route(`**/watchlist/${movie.id}`, (route) => route.fulfill(answer(503, "Unavailable", "UNAVAILABLE")), { times: 1 });
  await page.route(`**/hidden-titles/${movie.id}`,
    (route) => route.fulfill(answer(429, "Too many requests", "RATE_LIMITED", { "Retry-After": "541" })), { times: 1 });
  await watchlist.click();
  await ui(error).toHaveText("Chưa lưu được thay đổi. Vui lòng thử lại.");
  await ui(watchlist).toHaveText("✓ Đã lưu");
  expect(await listed(api, b, "watchlist")).toContain(movie.id);
  // The same title elsewhere shows no error it did not cause; the change made there answers this one too.
  const elsewhere = card(page, "new", movie.id);
  await expect(elsewhere.getByTestId("engagement-error")).toHaveCount(0);
  await elsewhere.getByTestId("watchlist-button").click();
  await ui(watchlist).toHaveText("+ Lưu");
  await expect(error).toHaveCount(0);
  expect(await listed(api, b, "watchlist")).not.toContain(movie.id);
  await target.getByTestId("rec-hide").click();
  await ui(error).toHaveText("Bạn thay đổi quá nhiều lần. Hãy thử lại sau 10 phút.");
  await ui(target.getByTestId("rec-hide")).toHaveText("Không quan tâm");
  expect(await listed(api, b, "hidden-titles")).toEqual([]);

  // My list was read once. When reading it again fails, the page says so: what was empty is not called empty, and the
  // titles read before stay.
  const home = page.getByTestId("app-header").locator('a[href="/"]');
  await page.getByTestId("header-my-list").click();
  await ui(page.getByTestId("list-empty-hidden-titles")).toBeVisible();
  await ui(page.getByTestId("list-watchlist").getByTestId("list-entry")).toHaveCount(1);
  // Home reads the watchlist too: once that read is over, the page opened next has to ask again.
  const readAtHome = page.waitForResponse((response) => response.url().includes("/watchlist?"));
  await home.click();
  await (await readAtHome).finished();
  await ui(target).toBeVisible();
  await page.route(/\/(hidden-titles|watchlist)\?/, (route) => route.fulfill(answer(503, "Unavailable", "UNAVAILABLE")));
  await page.getByTestId("header-my-list").click();
  await ui(page.getByTestId("list-error-hidden-titles")).toBeVisible();
  await expect(page.getByTestId("list-empty-hidden-titles")).toHaveCount(0);
  await ui(page.getByTestId("list-error-watchlist")).toBeVisible();
  await expect(page.getByTestId("list-watchlist").getByTestId("list-entry")).toHaveCount(1);
  await page.unrouteAll({ behavior: "wait" });
  await page.getByTestId("list-error-hidden-titles").getByRole("button").click();
  await ui(page.getByTestId("list-empty-hidden-titles")).toBeVisible();
  await page.getByTestId("list-error-watchlist").getByRole("button").click();
  await expect(page.getByTestId("list-error-watchlist")).toHaveCount(0);

  // A title hidden since the last read is not in what was read: a failing read must not say "empty" then either.
  await home.click();
  await target.getByTestId("rec-hide").click();
  await ui(row(page, "blended").getByTestId("rec-hidden")).toBeVisible();
  await page.route("**/hidden-titles?**", (route) => route.fulfill(answer(503, "Unavailable", "UNAVAILABLE")));
  await page.getByTestId("header-my-list").click();
  await ui(page.getByTestId("list-error-hidden-titles")).toBeVisible();
  await expect(page.getByTestId("list-empty-hidden-titles")).toHaveCount(0);
  await page.unrouteAll({ behavior: "wait" });
  await page.getByTestId("list-error-hidden-titles").getByRole("button").click();
  await page.getByTestId("list-hidden-titles").getByTestId("list-toggle").click();
  await ui(page.getByTestId("list-hidden-titles").getByTestId("list-entry")).toHaveAttribute("data-present", "false");
  expect(await listed(api, b, "hidden-titles")).toEqual([]);

  // Lists that cannot be read say so; the title can still be saved.
  await page.route("**/watchlist?**", (route) => route.fulfill(answer(503, "Unavailable", "UNAVAILABLE")));
  await page.goto("/my-list");
  await ui(page.getByTestId("list-error-watchlist")).toBeVisible();
  await expect(page.getByTestId("list-empty-watchlist")).toHaveCount(0);
  await ui(page.getByTestId("list-empty-hidden-titles")).toBeVisible();
  await page.goto(`/title/${movie.id}`);
  await ui(page.getByTestId("title-actions-unread")).toBeVisible();
  const save = page.getByTestId("title-actions").getByTestId("watchlist-button");
  await save.click();
  await ui(save).toHaveText("✓ Đã lưu");
  expect(await listed(api, b, "watchlist")).toContain(movie.id);
  await page.unrouteAll({ behavior: "wait" });
  await page.getByTestId("title-actions-unread").getByRole("button").click();
  await expect(page.getByTestId("title-actions-unread")).toHaveCount(0);
  await ui(save).toHaveText("✓ Đã lưu");

  // Without the profiles there is no list to wait for.
  await page.route("**/api/core/v1/profiles", (route) => route.fulfill(answer(503, "Unavailable", "UNAVAILABLE")));
  await page.goto("/my-list");
  await ui(page.getByTestId("my-list-no-profile")).toBeVisible();
  await page.unrouteAll({ behavior: "wait" });
  await page.getByTestId("my-list-no-profile").getByRole("button").click();
  await ui(page.getByTestId("list-watchlist").getByTestId("list-entry")).toHaveCount(2);
  recordRa06Pass(35, "a 503 and a 429 were explained on the card that caused them, left the state as Core has it, and the next "
    + "attempts succeeded, the first one from another row, which also cleared the error; lists that could not be read said so "
    + "on both pages, never \"empty\", also when an earlier read had succeeded, were read on retry, and the title could be "
    + "saved meanwhile; so did My list without the profiles",
  { mocked: ["RA06 test 35: one watchlist DELETE answered 503 and one hide answered 429 with Retry-After",
    "RA06 test 35: reads of the hidden titles, the watchlist and the profiles answered 503 until each retry"] });
});
