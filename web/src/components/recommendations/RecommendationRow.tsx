"use client";

import { useEngagement, useEngagementList } from "@/lib/engagement/engagement-context";
import { fetchRow, ROW_TITLES, type RowName } from "@/lib/recommendations/lists";
import { useCoreClient } from "@/lib/session/session-context";
import { useProfileScoped } from "@/lib/session/use-profile-scoped";
import { RecommendationCard } from "./RecommendationCard";

/**
 * One recommendation row for the selected profile. Loads per profile (a switch never shows the previous profile's
 * row) and hides itself when empty or failing.
 */
export function RecommendationRow({ row, seed }: { row: RowName; seed?: string }) {
  const client = useCoreClient();
  const engagement = useEngagement();
  useEngagementList("watchlist");
  const state = useProfileScoped(
    async (profileId, signal) => {
      // Core leaves out what was hidden before it was asked; a hide confirmed later is this row's to apply.
      const asked = engagement?.confirmedChanges() ?? 0;
      return { asked, view: await fetchRow(client, profileId, row, seed, signal) };
    },
    [row, seed],
  );

  if (state.status !== "success" || !state.data || state.data.view.cards.length === 0) {
    return null;
  }
  const { asked, view } = state.data;
  return (
    <section data-testid={`rec-row-${row}`} aria-label={ROW_TITLES[row]} className="mb-8">
      <div className="mb-3 flex flex-wrap items-baseline gap-3">
        <h2 className="text-xl font-semibold">{ROW_TITLES[row]}</h2>
        {view.fallback ? (
          <span data-testid={`rec-fallback-${row}`} className="text-xs text-zinc-400">
            Gợi ý cá nhân tạm thời không khả dụng
          </span>
        ) : null}
      </div>
      <ul className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {view.cards.map((card) => (
          <li key={card.content.id}>
            <RecommendationCard
              card={card}
              hidden={engagement?.changedSince("hidden-titles", card.content.id, asked) ?? false}
            />
          </li>
        ))}
      </ul>
    </section>
  );
}
