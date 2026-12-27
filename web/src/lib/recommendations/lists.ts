import type { CoreClient } from "../core/client.ts";
import type { PublicContent } from "../core/types.ts";

// GET /v1/profiles/{profileId}/recommendations/lists/{list} and /recommendations/blended
// (contracts/http/core-analytics.v1.json 1.5.0, RA05.3, RA06.3, RA06.4).

/** The rows the pages show: Core's blended list and three of the V2 lists. */
export type RowName = "blended" | "similar" | "popular" | "new";
export type Reason = "GENRE_INTEREST" | "SIMILAR_GENRES" | "POPULAR" | "NEWLY_PUBLISHED";
export type FailureReason = "DISABLED" | "UNAVAILABLE" | "INVALID_RESPONSE" | "STALE" | "NO_VISIBLE_CANDIDATES";

export const ROW_LIMIT = 12;

/** What the play action opens: the movie, or the episode Core chose. Admission still decides the right to play. */
export interface PlayTarget {
  contentId: string;
  title: string;
  positionMs: number;
}

export interface ResumePoint extends PlayTarget {
  durationMs: number;
  updatedAt: string;
}

export interface RecommendationItem {
  content: PublicContent;
  reason: Reason;
  play: PlayTarget;
}

interface Answer<Item> {
  source: "ANALYTICS" | "FALLBACK";
  reason: FailureReason | null;
  algorithmVersion: string | null;
  updatedAt: string | null;
  items: Item[];
}

export interface RecommendationList extends Answer<RecommendationItem> {
  list: "personal" | "similar" | "popular" | "new";
}

export type BlendedItem =
  | (RecommendationItem & { group: "DISCOVERY"; resume: null })
  | { content: PublicContent; group: "CONTINUE_WATCHING"; reason: null; resume: ResumePoint; play: PlayTarget };

/** `source` and `reason` describe the discovery titles; continue watching is always Core's own history. */
export interface BlendedList extends Answer<BlendedItem> {
  blendVersion: string;
}

export const ROW_TITLES: Record<RowName, string> = {
  blended: "Dành cho bạn",
  similar: "Tương tự",
  popular: "Phổ biến",
  new: "Mới phát hành",
};

/** The reason shown on a card is exactly the rule that selected the title; nothing else is ever displayed. */
export const REASON_LABELS: Record<Reason, string> = {
  GENRE_INTEREST: "Hợp với thể loại bạn hay xem",
  SIMILAR_GENRES: "Cùng thể loại",
  POPULAR: "Nhiều người xem tuần này",
  NEWLY_PUBLISHED: "Mới phát hành",
};

/** Where a card comes from: the profile's history, Analytics' ranking, or Core's catalog when Analytics cannot answer. */
export type CardSource = "HISTORY" | "ANALYTICS" | "CATALOG";

export const SOURCE_LABELS: Record<CardSource, string> = {
  HISTORY: "Lịch sử xem",
  ANALYTICS: "Gợi ý",
  CATALOG: "Danh mục",
};

export interface Card {
  content: PublicContent;
  source: CardSource;
  /** The rule that selected a suggested title; null for one the profile is watching. */
  reason: Reason | null;
  reasonLabel: string;
  resume: ResumePoint | null;
  play: PlayTarget;
}

export function rowPath(profileId: string, row: RowName, seed?: string, limit: number = ROW_LIMIT): string {
  const base = `/profiles/${encodeURIComponent(profileId)}/recommendations`;
  const params = new URLSearchParams({ limit: String(limit) });
  if (row === "blended") {
    return `${base}/blended?${params.toString()}`;
  }
  if (row === "similar") {
    if (!seed) {
      throw new Error("A similar list needs a seed title");
    }
    params.set("contentId", seed);
  }
  return `${base}/lists/${row}?${params.toString()}`;
}

export interface RowView {
  cards: Card[];
  /** The suggested titles are Core's newest ones because Analytics could not answer. */
  fallback: boolean;
}

export async function fetchRow(
  client: Pick<CoreClient, "request">,
  profileId: string,
  row: RowName,
  seed?: string,
  signal?: AbortSignal,
): Promise<RowView> {
  return rowView(await client.request<RecommendationList | BlendedList>("GET", rowPath(profileId, row, seed), { signal }));
}

/**
 * What a row shows; without cards there is nothing honest to show and the row is hidden. A fallback keeps Core's own
 * titles, named as such. A card's reason is only ever a known rule's label.
 */
export function rowView(answer: RecommendationList | BlendedList): RowView {
  const fallback = answer.source === "FALLBACK";
  const cards = answer.items.flatMap((item): Card[] => {
    if ("group" in item && item.group === "CONTINUE_WATCHING") {
      return [{
        content: item.content,
        source: "HISTORY",
        reason: null,
        reasonLabel: "Bạn đang xem dở",
        resume: item.resume,
        play: item.play,
      }];
    }
    const { content, reason, play } = item;
    if (!Object.hasOwn(REASON_LABELS, reason)) {
      return [];
    }
    const source = fallback ? "CATALOG" : "ANALYTICS";
    return [{ content, source, reason, reasonLabel: REASON_LABELS[reason], resume: null, play }];
  });
  return { cards, fallback };
}
