"use client";

import { useEngagement, useEngagementAction } from "@/lib/engagement/engagement-context";
import { smallButtonClass } from "../ui";
import { ActionError } from "./ActionError";

/**
 * Saves the title to the profile's watchlist or takes it off; the state changes only once Core confirmed it. When the
 * list could not be read the title may be saved already: saving it again changes nothing.
 */
export function WatchlistButton({ contentId, title }: { contentId: string; title: string }) {
  const store = useEngagement();
  const { pending, error, run } = useEngagementAction("watchlist", contentId);
  if (!store) {
    return null;
  }
  const present = store.present("watchlist", contentId);
  const saved = present ?? false;
  const busy = pending !== null || (present === null && store.status("watchlist") !== "error");
  return (
    <>
      <button
        type="button"
        data-testid="watchlist-button"
        data-present={saved}
        aria-label={saved ? `Đã lưu ${title}. Bấm để bỏ lưu` : `Lưu ${title} vào danh sách của tôi`}
        aria-disabled={busy}
        onClick={() => (busy ? undefined : void run(!saved))}
        className={smallButtonClass}
      >
        {pending === null ? (saved ? "✓ Đã lưu" : "+ Lưu") : pending ? "Đang lưu..." : "Đang bỏ..."}
      </button>
      <ActionError message={error} />
    </>
  );
}
