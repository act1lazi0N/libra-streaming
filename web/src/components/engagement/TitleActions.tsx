"use client";

import { useEngagement, useEngagementAction, useEngagementList } from "@/lib/engagement/engagement-context";
import { errorClass, smallButtonClass } from "../ui";
import { ActionError } from "./ActionError";
import { WatchlistButton } from "./WatchlistButton";

/** The selected profile's own actions on a movie or series; nothing without a profile. */
export function TitleActions({ contentId, title }: { contentId: string; title: string }) {
  const store = useEngagement();
  useEngagementList("watchlist");
  useEngagementList("hidden-titles");
  const { pending, error, run } = useEngagementAction("hidden-titles", contentId);
  if (!store) {
    return null;
  }
  const present = store.present("hidden-titles", contentId);
  const hidden = present ?? false;
  const unread = (["watchlist", "hidden-titles"] as const).filter((list) => store.status(list) === "error");
  const busy = pending !== null || (present === null && store.status("hidden-titles") !== "error");
  return (
    <section data-testid="title-actions" aria-label="Danh sách của tôi" className="mt-6 space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <WatchlistButton contentId={contentId} title={title} />
        <button
          type="button"
          data-testid="hide-button"
          aria-label={`Không quan tâm ${title}`}
          aria-pressed={hidden}
          aria-disabled={busy}
          onClick={() => (busy ? undefined : void run(!hidden))}
          className={smallButtonClass}
        >
          {pending === null
            ? hidden
              ? "✓ Không quan tâm"
              : "Không quan tâm"
            : pending
              ? "Đang ẩn..."
              : "Đang hoàn tác..."}
        </button>
        <ActionError message={error} />
      </div>
      {hidden ? (
        <p data-testid="title-hidden" className="text-xs text-zinc-400">
          Nội dung này không xuất hiện trong gợi ý của bạn. Bấm lại để hoàn tác.
        </p>
      ) : null}
      {unread.length > 0 ? (
        <div role="alert" data-testid="title-actions-unread" className={`flex flex-wrap items-center gap-3 ${errorClass}`}>
          <span>Chưa đọc được danh sách của bạn, trạng thái bên trên có thể chưa đúng.</span>
          <button
            type="button"
            onClick={() => unread.forEach((list) => void store.load(list))}
            className={smallButtonClass}
          >
            Thử lại
          </button>
        </div>
      ) : null}
    </section>
  );
}
