import assert from "node:assert/strict";
import { describe, test } from "node:test";
import type { ContentKind, PublicContent } from "../core/types.ts";
import {
  fetchRow,
  REASON_LABELS,
  type BlendedItem,
  type BlendedList,
  type RecommendationItem,
  type RecommendationList,
  ROW_LIMIT,
  rowPath,
  rowView,
} from "./lists.ts";

const PROFILE = "4a4a4a4a-4444-4444-8444-444444444444";
const SEED = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

function content(id: string, kind: ContentKind = "MOVIE"): PublicContent {
  return {
    id,
    kind,
    parentId: null,
    ordinal: null,
    revision: 1,
    metadata: {
      title: id,
      description: "",
      genres: ["drama"],
      releaseYear: 2020,
      language: "vi",
      credits: [],
      imageReferences: [],
      accessTier: "PREMIUM",
    },
    mediaReady: true,
    durationSeconds: 60,
    publishedAt: "2026-11-01T00:00:00Z",
  };
}

function item(id: string, reason: RecommendationItem["reason"]): RecommendationItem {
  return { content: content(id), reason, play: { contentId: id, title: id, positionMs: 0 } };
}

const analytics = { source: "ANALYTICS", reason: null, algorithmVersion: "rules-v1", updatedAt: "2026-11-23T08:00:00Z" } as const;
const failed = { source: "FALLBACK", reason: "UNAVAILABLE", algorithmVersion: null, updatedAt: null } as const;

function list(overrides: Partial<RecommendationList> = {}): RecommendationList {
  return { ...analytics, list: "popular", items: [item("m1", "GENRE_INTEREST"), item("m2", "POPULAR")], ...overrides };
}

const RESUME = { contentId: "e2", title: "Episode 2", positionMs: 30_000, durationMs: 120_000, updatedAt: "2026-12-26T08:00:00Z" };
const CONTINUING: BlendedItem = {
  content: content("s1", "SERIES"),
  group: "CONTINUE_WATCHING",
  reason: null,
  resume: RESUME,
  play: { contentId: "e2", title: "Episode 2", positionMs: 30_000 },
};

function discovery(id: string, reason: RecommendationItem["reason"]): BlendedItem {
  return { ...item(id, reason), group: "DISCOVERY", resume: null };
}

describe("request", () => {
  test("paths per row; only similar carries the seed", () => {
    const base = `/profiles/${PROFILE}/recommendations`;
    assert.equal(rowPath(PROFILE, "blended"), `${base}/blended?limit=${ROW_LIMIT}`);
    assert.equal(rowPath(PROFILE, "new", undefined, 5), `${base}/lists/new?limit=5`);
    assert.equal(rowPath(PROFILE, "popular", SEED), `${base}/lists/popular?limit=${ROW_LIMIT}`);
    assert.equal(rowPath(PROFILE, "similar", SEED), `${base}/lists/similar?limit=${ROW_LIMIT}&contentId=${SEED}`);
    assert.throws(() => rowPath(PROFILE, "similar"));
  });

  test("fetch is a GET with the abort signal", async () => {
    const calls: unknown[][] = [];
    const signal = new AbortController().signal;
    const view = await fetchRow({
      request: async <T,>(...args: unknown[]): Promise<T> => {
        calls.push(args);
        return list() as T;
      },
    }, PROFILE, "popular", undefined, signal);
    assert.deepEqual(view.cards.map((card) => card.content.id), ["m1", "m2"]);
    assert.deepEqual(calls, [["GET", rowPath(PROFILE, "popular"), { signal }]]);
  });
});

describe("row view", () => {
  test("suggested titles keep their order, reasons and play targets", () => {
    const series = { ...item("m2", "POPULAR"), play: { contentId: "e9", title: "Episode 9", positionMs: 4_000 } };
    const view = rowView(list({ items: [item("m1", "GENRE_INTEREST"), series] }));
    assert.equal(view.fallback, false);
    assert.deepEqual(view.cards.map((card) => [card.content.id, card.source, card.reason, card.reasonLabel, card.play.contentId]), [
      ["m1", "ANALYTICS", "GENRE_INTEREST", REASON_LABELS.GENRE_INTEREST, "m1"],
      ["m2", "ANALYTICS", "POPULAR", REASON_LABELS.POPULAR, "e9"],
    ]);
    assert.equal(view.cards[1].play, series.play);
  });

  test("a blended list keeps Core's order; what is being watched says so and carries the point to resume", () => {
    const blend: BlendedList = {
      ...analytics,
      blendVersion: "blend-v1",
      items: [CONTINUING, discovery("m1", "GENRE_INTEREST")],
    };
    const { cards, fallback } = rowView(blend);
    assert.equal(fallback, false);
    assert.deepEqual(cards.map((card) => [card.content.id, card.source, card.reason]), [
      ["s1", "HISTORY", null],
      ["m1", "ANALYTICS", "GENRE_INTEREST"],
    ]);
    assert.equal(cards[0].resume, RESUME);
    assert.equal(cards[0].play.contentId, "e2");
    assert.equal(cards[1].resume, null);
  });

  test("a fallback names Core's catalog as the source, except for what is being watched", () => {
    const blend: BlendedList = { ...failed, blendVersion: "blend-v1", items: [CONTINUING, discovery("n1", "NEWLY_PUBLISHED")] };
    const { cards, fallback } = rowView(blend);
    assert.equal(fallback, true);
    assert.deepEqual(cards.map((card) => card.source), ["HISTORY", "CATALOG"]);
    assert.equal(rowView(list({ ...failed, items: [item("n1", "NEWLY_PUBLISHED")] })).cards[0].source, "CATALOG");
  });

  test("an empty list has no cards, also as a fallback", () => {
    assert.deepEqual(rowView(list({ items: [] })), { cards: [], fallback: false });
    assert.deepEqual(rowView(list({ ...failed, items: [] })), { cards: [], fallback: true });
  });

  test("an unknown reason is never shown", () => {
    const odd = item("x", "SPONSORED" as RecommendationItem["reason"]);
    const inherited = item("y", "toString" as RecommendationItem["reason"]);
    const view = rowView(list({ items: [odd, inherited, item("m1", "SIMILAR_GENRES")] }));
    assert.deepEqual(view.cards.map((card) => card.content.id), ["m1"]);
  });

  test("every reason has a label", () => {
    assert.deepEqual(Object.keys(REASON_LABELS).sort(), ["GENRE_INTEREST", "NEWLY_PUBLISHED", "POPULAR", "SIMILAR_GENRES"]);
  });
});
