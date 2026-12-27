"use client";

import Link from "next/link";
import { useEngagement, useEngagementAction, useEngagementList } from "@/lib/engagement/engagement-context";
import type { EngagementEntry, EngagementList } from "@/lib/engagement/store";
import { cardClass, errorClass, secondaryButtonClass, smallButtonClass } from "../ui";
import { ActionError } from "./ActionError";

interface Props {
  list: EngagementList;
  heading: string;
  note?: string;
  empty: string;
  remove: { idle: string; busy: string };
  removed: string;
}

/** One of the profile's lists. A title taken off here keeps its place, with an undo, until the page is opened again. */
export function ProfileList({ list, heading, note, empty, remove, removed }: Props) {
  const store = useEngagement();
  useEngagementList(list);
  const status = store?.status(list) ?? "idle";
  const entries = store?.entries(list) ?? [];
  // A title saved a moment ago on another page is not among the entries before they are read again.
  const outdated = status === "ready" && store !== null && store.outdated(list);
  // Also when an earlier read succeeded: what it gave stays, but nobody may say from it that the list is empty now.
  const failed = store?.failed(list) ?? false;
  const loading = !failed && (status !== "ready" || outdated);
  return (
    <section data-testid={`list-${list}`} aria-label={heading} className="mt-10">
      <h2 className="text-xl font-semibold tracking-tight">{heading}</h2>
      {note ? <p className="mt-1 text-sm text-zinc-400">{note}</p> : null}
      {loading ? (
        <p role="status" className="mt-4 text-zinc-400">
          Đang tải...
        </p>
      ) : null}
      {failed ? (
        <div data-testid={`list-error-${list}`} className="mt-4 space-y-3">
          <p role="alert" className={errorClass}>
            Không thể tải danh sách. Vui lòng thử lại.
          </p>
          <button type="button" onClick={() => void store?.load(list)} className={secondaryButtonClass}>
            Thử lại
          </button>
        </div>
      ) : null}
      {status === "ready" && !outdated && !failed && entries.length === 0 ? (
        <p data-testid={`list-empty-${list}`} className="mt-4 text-zinc-400">
          {empty}
        </p>
      ) : null}
      {entries.length > 0 ? (
        <ul className="mt-4 space-y-2">
          {entries.map((entry) => (
            <Row
              key={entry.contentId}
              list={list}
              entry={entry}
              present={store?.present(list, entry.contentId) ?? true}
              remove={remove}
              removed={removed}
            />
          ))}
        </ul>
      ) : null}
    </section>
  );
}

function Row({ list, entry, present, remove, removed }: Pick<Props, "list" | "remove" | "removed"> & {
  entry: EngagementEntry;
  present: boolean;
}) {
  const { pending, error, run } = useEngagementAction(list, entry.contentId);
  const label = present ? remove.idle : "Hoàn tác";
  return (
    <li
      data-testid="list-entry"
      data-content-id={entry.contentId}
      data-present={present}
      className={`${cardClass} flex flex-wrap items-center gap-3 p-4`}
    >
      <div className="min-w-0 flex-1">
        <Link href={`/title/${encodeURIComponent(entry.contentId)}`} className="font-medium hover:underline">
          {entry.title}
        </Link>
        <p className="text-xs text-zinc-400">
          {present ? (entry.kind === "SERIES" ? "Phim bộ" : "Phim lẻ") : <span role="status">{removed}</span>}
        </p>
      </div>
      <button
        type="button"
        data-testid="list-toggle"
        aria-label={`${label}: ${entry.title}`}
        aria-disabled={pending !== null}
        onClick={() => (pending === null ? void run(!present) : undefined)}
        className={smallButtonClass}
      >
        {pending === null ? label : pending ? "Đang hoàn tác..." : remove.busy}
      </button>
      <ActionError message={error} />
    </li>
  );
}
