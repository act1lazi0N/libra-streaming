import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { CoreNetworkError, CoreProblem } from "../core/errors.ts";
import { describeEngagementError, EngagementStore, type EngagementEntry } from "./store.ts";

const PROFILE = "4a4a4a4a-4444-4444-8444-444444444444";

interface Call {
  method: string;
  path: string;
  resolve(value?: unknown): void;
  reject(error: unknown): void;
}

/** A Core whose answers are given by hand, in any order. */
function fakeCore() {
  const calls: Call[] = [];
  const request = <T,>(method: string, path: string): Promise<T> =>
    new Promise<T>((resolve, reject) => {
      calls.push({ method, path, resolve: (value) => resolve(value as T), reject });
    });
  return { calls, store: new EngagementStore({ request }, PROFILE) };
}

const flush = () => new Promise<void>((resolve) => setImmediate(resolve));

function entry(contentId: string): EngagementEntry {
  return { contentId, kind: "MOVIE", title: `Title ${contentId}` };
}

async function loaded(...ids: string[]) {
  const core = fakeCore();
  void core.store.load("watchlist");
  core.calls[0].resolve(ids.map(entry));
  await flush();
  core.calls.length = 0;
  return core;
}

describe("reading a list", () => {
  test("nothing is known until Core has answered", async () => {
    const { store, calls } = fakeCore();
    assert.equal(store.status("watchlist"), "idle");
    assert.equal(store.present("watchlist", "a"), null);
    void store.load("watchlist");
    assert.equal(store.status("watchlist"), "loading");
    assert.equal(store.present("watchlist", "a"), null);
    assert.deepEqual([calls[0].method, calls[0].path], ["GET", `/profiles/${PROFILE}/watchlist?limit=100&offset=0`]);
    calls[0].resolve([entry("a")]);
    await flush();
    assert.equal(store.status("watchlist"), "ready");
    assert.equal(store.present("watchlist", "a"), true);
    assert.equal(store.present("watchlist", "b"), false);
    // The other list was not asked for.
    assert.equal(store.status("hidden-titles"), "idle");
    assert.equal(store.present("hidden-titles", "a"), null);
  });

  test("a full page is followed by the next one, and a title shifted into both counts once", async () => {
    const { store, calls } = fakeCore();
    void store.load("hidden-titles");
    calls[0].resolve(Array.from({ length: 100 }, (_, i) => entry(`t${i}`)));
    await flush();
    assert.equal(calls[1].path, `/profiles/${PROFILE}/hidden-titles?limit=100&offset=100`);
    assert.equal(store.status("hidden-titles"), "loading");
    calls[1].resolve([entry("t99"), entry("t100")]);
    await flush();
    assert.equal(calls.length, 2);
    assert.equal(store.entries("hidden-titles").length, 101);
    assert.equal(store.present("hidden-titles", "t100"), true);
  });

  test("the read stops at the last page Core serves", async () => {
    const { store, calls } = fakeCore();
    void store.load("watchlist");
    for (let page = 0; page < 101; page += 1) {
      calls[page].resolve(Array.from({ length: 100 }, (_, i) => entry(`${page}-${i}`)));
      await flush();
    }
    assert.equal(calls.length, 101);
    assert.equal(store.status("watchlist"), "ready");
    assert.equal(store.entries("watchlist").length, 10_100);
  });

  test("a second read joins the one in progress; a later one replaces the entries", async () => {
    const { store, calls } = fakeCore();
    void store.load("watchlist");
    void store.load("watchlist");
    assert.equal(calls.length, 1);
    calls[0].resolve([entry("a")]);
    await flush();
    void store.load("watchlist");
    assert.equal(calls.length, 2);
    // What was read stays in use while the page reads again.
    assert.equal(store.status("watchlist"), "ready");
    assert.equal(store.present("watchlist", "a"), true);
    calls[1].resolve([entry("b")]);
    await flush();
    assert.equal(store.present("watchlist", "a"), false);
    assert.deepEqual(store.entries("watchlist").map((e) => e.contentId), ["b"]);
  });

  test("a failed read is an error only when nothing was read before, and can be repeated", async () => {
    const { store, calls } = fakeCore();
    const first = store.load("watchlist");
    calls[0].reject(new CoreNetworkError());
    await first; // never rejects
    assert.equal(store.status("watchlist"), "error");
    assert.equal(store.present("watchlist", "a"), null);
    void store.load("watchlist");
    assert.equal(store.status("watchlist"), "loading");
    calls[1].resolve([entry("a")]);
    await flush();
    void store.load("watchlist");
    calls[2].reject(new CoreProblem(503, "UNAVAILABLE", null, null));
    await flush();
    assert.equal(store.status("watchlist"), "ready");
    assert.equal(store.present("watchlist", "a"), true);
  });

  test("a failure on the second page never passes for the whole list", async () => {
    const { store, calls } = fakeCore();
    void store.load("watchlist");
    calls[0].resolve(Array.from({ length: 100 }, (_, i) => entry(`t${i}`)));
    await flush();
    calls[1].reject(new CoreNetworkError());
    await flush();
    assert.equal(store.status("watchlist"), "error");
    assert.equal(store.present("watchlist", "t1"), null);
  });
});

describe("changing a title", () => {
  test("it is pending until Core confirms, and only then done", async () => {
    const { store, calls } = await loaded("a");
    const adding = store.set("watchlist", "b/1", true);
    assert.deepEqual([calls[0].method, calls[0].path], ["PUT", `/profiles/${PROFILE}/watchlist/b%2F1`]);
    assert.equal(store.pending("watchlist", "b/1"), true);
    assert.equal(store.present("watchlist", "b/1"), false);
    calls[0].resolve();
    await adding;
    assert.equal(store.pending("watchlist", "b/1"), null);
    assert.equal(store.present("watchlist", "b/1"), true);

    const removing = store.set("watchlist", "a", false);
    assert.equal(calls[1].method, "DELETE");
    assert.equal(store.pending("watchlist", "a"), false);
    assert.equal(store.present("watchlist", "a"), true);
    calls[1].resolve();
    await removing;
    assert.equal(store.present("watchlist", "a"), false);
    // The page can still show it, with the undo.
    assert.deepEqual(store.entries("watchlist").map((e) => e.contentId), ["a"]);
  });

  test("a refused change leaves the state as it was and can be tried again", async () => {
    const { store, calls } = await loaded("a");
    const problem = new CoreProblem(429, "RATE_LIMITED", null, 120);
    const removing = store.set("watchlist", "a", false);
    calls[0].reject(problem);
    await assert.rejects(removing, (error) => error === problem);
    assert.equal(store.pending("watchlist", "a"), null);
    assert.equal(store.present("watchlist", "a"), true);
    assert.equal(store.confirmedChanges(), 0);
    const again = store.set("watchlist", "a", false);
    calls[1].resolve();
    await again;
    assert.equal(store.present("watchlist", "a"), false);
  });

  test("one request at a time per title and list; the two lists and other titles are independent", async () => {
    const { store, calls } = await loaded();
    const first = store.set("watchlist", "a", true);
    assert.equal(store.set("watchlist", "a", true), first);
    assert.equal(calls.length, 1);
    void store.set("watchlist", "b", true);
    void store.set("hidden-titles", "a", true);
    assert.deepEqual(calls.map((call) => call.path), [
      `/profiles/${PROFILE}/watchlist/a`,
      `/profiles/${PROFILE}/watchlist/b`,
      `/profiles/${PROFILE}/hidden-titles/a`,
    ]);
    calls[2].resolve();
    await flush();
    assert.equal(store.present("hidden-titles", "a"), true);
    assert.equal(store.present("watchlist", "a"), false);
    assert.equal(store.pending("watchlist", "a"), true);
  });

  test("a change is known even when the list was never read", async () => {
    const { store, calls } = fakeCore();
    const hiding = store.set("hidden-titles", "a", true);
    calls[0].resolve();
    await hiding;
    assert.equal(store.present("hidden-titles", "a"), true);
    assert.equal(store.present("hidden-titles", "b"), null);
  });
});

describe("answers and changes that cross", () => {
  test("a change confirmed after a read was sent wins over its answer, whichever way the answer went", async () => {
    for (const answer of [[], [entry("a")]]) {
      const { store, calls } = fakeCore();
      void store.load("watchlist");
      const adding = store.set("watchlist", "a", true);
      calls[1].resolve();
      await adding;
      calls[0].resolve(answer);
      await flush();
      assert.equal(store.present("watchlist", "a"), true);
    }
  });

  test("a read sent after the change is newer and wins, as when another tab undid it", async () => {
    const { store, calls } = await loaded();
    const adding = store.set("watchlist", "a", true);
    calls[0].resolve();
    await adding;
    void store.load("watchlist");
    calls[1].resolve([]);
    await flush();
    assert.equal(store.present("watchlist", "a"), false);
  });

  test("the entries are outdated from a confirmed addition until they are read again, never by a removal", async () => {
    const { store, calls } = await loaded("a");
    void store.set("watchlist", "a", false);
    calls[0].resolve();
    await flush();
    assert.equal(store.outdated("watchlist"), false);
    void store.set("watchlist", "b", true);
    assert.equal(store.outdated("watchlist"), false);
    calls[1].resolve();
    await flush();
    assert.equal(store.outdated("watchlist"), true);
    assert.equal(store.outdated("hidden-titles"), false);
    // A failed read leaves them outdated; a complete one does not.
    void store.load("watchlist");
    assert.equal(store.failed("watchlist"), false);
    calls[2].reject(new CoreNetworkError());
    await flush();
    assert.deepEqual([store.status("watchlist"), store.failed("watchlist"), store.outdated("watchlist")], ["ready", true, true]);
    void store.load("watchlist");
    assert.equal(store.failed("watchlist"), false);
    calls[3].resolve([entry("b")]);
    await flush();
    assert.equal(store.outdated("watchlist"), false);
    // Putting back a title that is still among the entries changes nothing.
    void store.set("watchlist", "b", false);
    calls[4].resolve();
    await flush();
    void store.set("watchlist", "b", true);
    calls[5].resolve();
    await flush();
    assert.equal(store.outdated("watchlist"), false);
  });

  test("joining a read that was sent before an addition reads the list again, once", async () => {
    const { store, calls } = await loaded();
    void store.load("watchlist");
    void store.set("watchlist", "a", true);
    calls[1].resolve();
    await flush();
    const joined = Promise.all([store.load("watchlist"), store.load("watchlist")]);
    assert.equal(calls.length, 2);
    calls[0].resolve([]);
    await flush();
    assert.deepEqual([calls.length, store.outdated("watchlist"), store.failed("watchlist")], [3, true, false]);
    calls[2].resolve([entry("a")]);
    await joined;
    assert.equal(calls.length, 3);
    assert.deepEqual([store.entries("watchlist").length, store.outdated("watchlist")], [1, false]);
  });

  test("a joined read that failed is not repeated by itself", async () => {
    const { store, calls } = await loaded();
    void store.load("watchlist");
    void store.set("watchlist", "a", true);
    calls[1].resolve();
    await flush();
    const joined = store.load("watchlist");
    calls[0].reject(new CoreNetworkError());
    await joined;
    assert.equal(calls.length, 2);
    assert.deepEqual([store.outdated("watchlist"), store.failed("watchlist")], [true, true]);
  });

  test("a recommendation list applies only the hides confirmed after it was asked for", async () => {
    const { store, calls } = fakeCore();
    const before = store.set("hidden-titles", "a", true);
    calls[0].resolve();
    await before;
    const asked = store.confirmedChanges();
    // Core left "a" out of this list itself; if it is there all the same, another tab brought it back.
    assert.equal(store.changedSince("hidden-titles", "a", asked), null);
    const hiding = store.set("hidden-titles", "b", true);
    assert.equal(store.changedSince("hidden-titles", "b", asked), null);
    calls[1].resolve();
    await hiding;
    assert.equal(store.changedSince("hidden-titles", "b", asked), true);
    const undoing = store.set("hidden-titles", "b", false);
    calls[2].resolve();
    await undoing;
    assert.equal(store.changedSince("hidden-titles", "b", asked), false);
  });
});

describe("subscribers", () => {
  test("hear every visible change, and nothing once they left", async () => {
    const { store, calls } = fakeCore();
    const versions: number[] = [];
    const leave = store.subscribe(() => versions.push(store.getVersion()));
    void store.load("watchlist");
    calls[0].resolve([]);
    await flush();
    const adding = store.set("watchlist", "a", true);
    calls[1].resolve();
    await adding;
    assert.equal(versions.length, 4);
    assert.equal(new Set(versions).size, 4);
    leave();
    void store.set("watchlist", "a", false);
    assert.equal(versions.length, 4);
  });
});

describe("messages", () => {
  test("say what stopped the change", () => {
    const limited = (seconds: number | null) => describeEngagementError(new CoreProblem(429, "RATE_LIMITED", null, seconds));
    assert.match(limited(61), /sau 2 phút/);
    assert.match(limited(1), /sau 1 phút/);
    assert.match(limited(null), /sau ít phút/);
    assert.match(describeEngagementError(new CoreProblem(404, "NOT_FOUND", null, null)), /không còn được phát hành/);
    assert.match(describeEngagementError(new CoreProblem(401, "INVALID_CREDENTIALS", null, null)), /hết hạn/);
    for (const error of [new CoreNetworkError(), new CoreProblem(503, null, null, null), new TypeError("boom")]) {
      assert.match(describeEngagementError(error), /Vui lòng thử lại/);
    }
  });
});
