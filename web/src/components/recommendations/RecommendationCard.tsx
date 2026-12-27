"use client";

import Link from "next/link";
import { useLayoutEffect, useRef } from "react";
import { ActionError } from "@/components/engagement/ActionError";
import { WatchlistButton } from "@/components/engagement/WatchlistButton";
import { ProgressBar } from "@/components/watch/ProgressBar";
import { tierLabel } from "@/lib/catalog/catalog";
import { useEngagementAction } from "@/lib/engagement/engagement-context";
import { SOURCE_LABELS, type Card } from "@/lib/recommendations/lists";
import { cardClass, smallButtonClass } from "../ui";

/**
 * One suggested title: where it comes from, why, and what can be done with it. The play action opens the movie or the
 * episode Core named; the watch page asks for admission, which decides the right to play and the position. A title
 * hidden since the list was asked for leaves its place to the undo.
 */
export function RecommendationCard({ card, hidden }: { card: Card; hidden: boolean }) {
  const { content, play, resume } = card;
  const { title } = content.metadata;
  const { pending, error, run } = useEngagementAction("hidden-titles", content.id);
  const button = useRef<HTMLButtonElement>(null);
  const pressed = useRef(false);
  const change = (present: boolean) => {
    if (pending === null) {
      pressed.current = true;
      void run(present).then((done) => {
        if (!done) {
          pressed.current = false;
        }
      });
    }
  };
  // The button that was pressed goes away with its state, and the browser drops the focus it had. The one that replaces
  // it takes it over, unless the viewer has moved on or the change was made somewhere else.
  useLayoutEffect(() => {
    if (pressed.current && document.activeElement === document.body) {
      button.current?.focus({ preventScroll: true });
    }
    pressed.current = false;
  }, [hidden]);

  if (hidden) {
    return (
      <div data-testid="rec-hidden" data-content-id={content.id} className={`${cardClass} flex h-full flex-col justify-center gap-3 border-dashed p-4`}>
        <p className="text-sm text-zinc-400">Đã ẩn “{title}” khỏi gợi ý.</p>
        <div className="flex flex-wrap gap-2">
          <button
            type="button"
            data-testid="rec-undo"
            ref={button}
            aria-label={`Hoàn tác ẩn ${title}`}
            aria-disabled={pending !== null}
            onClick={() => change(false)}
            className={smallButtonClass}
          >
            {pending === null ? "Hoàn tác" : "Đang hoàn tác..."}
          </button>
          <ActionError message={error} />
        </div>
      </div>
    );
  }
  return (
    <article
      data-testid="rec-card"
      data-content-id={content.id}
      data-source={card.source}
      data-reason={card.reason ?? undefined}
      data-play-id={play.contentId}
      className={`${cardClass} flex h-full flex-col p-4`}
    >
      <span className="text-[11px] uppercase tracking-wider text-amber-400">
        {content.kind === "SERIES" ? "Phim bộ" : "Phim lẻ"}
      </span>
      <Link
        href={`/title/${encodeURIComponent(content.id)}`}
        data-testid="rec-title"
        className="mt-1 line-clamp-2 text-sm font-medium hover:underline focus:outline-none focus:ring-2 focus:ring-amber-300"
      >
        {title}
      </Link>
      <p className="mt-2 text-xs text-zinc-400">
        <span data-testid="rec-source">{SOURCE_LABELS[card.source]}</span>
        {" · "}
        <span data-testid="rec-reason">{card.reasonLabel}</span>
      </p>
      {play.contentId !== content.id ? (
        <p data-testid="rec-episode" className="mt-1 truncate text-xs text-zinc-300">
          {play.title}
        </p>
      ) : null}
      {resume ? <ProgressBar item={resume} testId="rec-progress" /> : null}
      <p className="mt-2 text-[11px] text-zinc-500">{tierLabel(content.metadata.accessTier)}</p>
      <div className="mt-auto flex flex-wrap items-center gap-2 pt-3">
        <Link
          href={`/watch/${encodeURIComponent(play.contentId)}`}
          data-testid="rec-play"
          aria-label={`${play.positionMs > 0 ? "Xem tiếp" : "Xem ngay"}: ${play.title}`}
          className="inline-flex items-center rounded-md bg-amber-400 px-2.5 py-1 text-xs font-medium text-zinc-950 hover:bg-amber-300 focus:outline-none focus:ring-2 focus:ring-amber-300"
        >
          {play.positionMs > 0 ? "Xem tiếp" : "Xem ngay"}
        </Link>
        <WatchlistButton contentId={content.id} title={title} />
        <button
          type="button"
          data-testid="rec-hide"
          ref={button}
          aria-label={`Không quan tâm ${title}`}
          aria-disabled={pending !== null}
          onClick={() => change(true)}
          className={smallButtonClass}
        >
          {pending === null ? "Không quan tâm" : "Đang ẩn..."}
        </button>
        <ActionError message={error} />
      </div>
    </article>
  );
}
