import type { CoreClient } from "../core/client.ts";
import { isProblem } from "../core/errors.ts";

// GET/PUT/DELETE /v1/profiles/{profileId}/watchlist and /hidden-titles (contracts/http/core-community.v1.json 1.1.0).

type Requester = Pick<CoreClient, "request">;

/** The two lists of a profile, by their path segment. They are independent: neither changes the other. */
export type EngagementList = "watchlist" | "hidden-titles";

export interface EngagementEntry {
  contentId: string;
  kind: "MOVIE" | "SERIES";
  title: string;
}

export type ListStatus = "idle" | "loading" | "ready" | "error";

const PAGE_SIZE = 100;
/** The largest offset Core accepts. */
const MAX_OFFSET = 10_000;

/** A change Core confirmed; `at` is its place in the order in which this tab saw confirmations. */
interface Confirmed {
  present: boolean;
  at: number;
}

interface HeldList {
  status: ListStatus;
  entries: readonly EngagementEntry[];
  ids: ReadonlySet<string>;
  /** How many changes were confirmed when the read that gave `entries` was sent. */
  askedAt: number;
  reading: Promise<void> | null;
  /** The last read that ended failed, and none has started since. */
  failed: boolean;
  confirmed: Map<string, Confirmed>;
  pending: Map<string, { present: boolean; request: Promise<void> }>;
}

function emptyList(): HeldList {
  return {
    status: "idle",
    entries: [],
    ids: new Set(),
    askedAt: 0,
    reading: null,
    failed: false,
    confirmed: new Map(),
    pending: new Map(),
  };
}

/**
 * One profile's watchlist and "not interested" list as this tab knows them. Nothing is shown as done before Core
 * confirmed it. An answer that was asked for before a change was confirmed may or may not include that change, so the
 * change wins over it; an answer asked for later is newer and wins over the change.
 *
 * A store belongs to one profile for its whole life: after a profile switch the page uses another one, and whatever
 * the old one still receives reaches nobody.
 */
export class EngagementStore {
  private readonly client: Requester;
  private readonly profileId: string;
  private readonly lists: Record<EngagementList, HeldList> = { watchlist: emptyList(), "hidden-titles": emptyList() };
  private readonly listeners = new Set<() => void>();
  private version = 0;
  private changes = 0;

  constructor(client: Requester, profileId: string) {
    this.client = client;
    this.profileId = profileId;
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  /** Changes whenever anything below may answer differently. */
  readonly getVersion = (): number => this.version;

  /** Taken before a recommendation list is asked for, to tell which later changes its answer may miss. */
  confirmedChanges(): number {
    return this.changes;
  }

  status(list: EngagementList): ListStatus {
    return this.lists[list].status;
  }

  /** The titles of the last complete read, newest first; one removed since is still among them. */
  entries(list: EngagementList): readonly EngagementEntry[] {
    return this.lists[list].entries;
  }

  /**
   * Whether `entries` lack a title that was put on the list since they were read. They are then not the whole list,
   * and nobody may say that it is empty.
   */
  outdated(list: EngagementList): boolean {
    const held = this.lists[list];
    return [...held.confirmed].some(([id, change]) => change.present && change.at > held.askedAt && !held.ids.has(id));
  }

  /** Whether the last read failed and none is running, also when `entries` still hold what was read before. */
  failed(list: EngagementList): boolean {
    return this.lists[list].failed;
  }

  /** Whether the title is on the list; null while Core has not said. */
  present(list: EngagementList, contentId: string): boolean | null {
    const held = this.lists[list];
    return this.changedSince(list, contentId, held.askedAt)
      ?? (held.status === "ready" ? held.ids.has(contentId) : null);
  }

  /** What a change confirmed after `asked` made of the title; null when there was none. */
  changedSince(list: EngagementList, contentId: string, asked: number): boolean | null {
    const change = this.lists[list].confirmed.get(contentId);
    return change && change.at > asked ? change.present : null;
  }

  /** The state being asked of Core for the title now; null when nothing is. */
  pending(list: EngagementList, contentId: string): boolean | null {
    return this.lists[list].pending.get(contentId)?.present ?? null;
  }

  /**
   * Reads the whole list, or joins the read in progress. What was read before stays in use until then, and after a
   * failure. Never rejects: `status` and `failed` tell.
   */
  load(list: EngagementList): Promise<void> {
    const held = this.lists[list];
    if (held.reading) {
      // It may have been sent before the last addition and come back without it: then the list is read once more.
      return held.reading.then(() => (this.outdated(list) && !held.failed ? this.load(list) : undefined));
    }
    if (held.status !== "ready") {
      held.status = "loading";
    }
    held.failed = false;
    const asked = this.changes;
    held.reading = this.readAll(list).then(
      (entries) => {
        held.entries = entries;
        held.ids = new Set(entries.map((entry) => entry.contentId));
        held.askedAt = asked;
        held.status = "ready";
      },
      () => {
        held.failed = true;
        if (held.status !== "ready") {
          held.status = "error";
        }
      },
    ).finally(() => {
      held.reading = null;
      this.emit();
    });
    this.emit();
    return held.reading;
  }

  /**
   * Puts the title on the list or takes it off. Rejects with Core's problem; the state then stays what it was, and
   * since both requests are idempotent, asking again is safe even when the lost answer was a success. One request per
   * title and list at a time: a call during one joins it.
   */
  set(list: EngagementList, contentId: string, present: boolean): Promise<void> {
    const held = this.lists[list];
    const running = held.pending.get(contentId);
    if (running) {
      return running.request;
    }
    const request = this.client
      .request<void>(present ? "PUT" : "DELETE", `${this.path(list)}/${encodeURIComponent(contentId)}`)
      .then(() => {
        this.changes += 1;
        held.confirmed.set(contentId, { present, at: this.changes });
      })
      .finally(() => {
        held.pending.delete(contentId);
        this.emit();
      });
    held.pending.set(contentId, { present, request });
    this.emit();
    return request;
  }

  private path(list: EngagementList): string {
    return `/profiles/${encodeURIComponent(this.profileId)}/${list}`;
  }

  /** Every page: a card can only say "saved" for sure when the whole list is known. */
  private async readAll(list: EngagementList): Promise<EngagementEntry[]> {
    const entries = new Map<string, EngagementEntry>();
    for (let offset = 0; offset <= MAX_OFFSET; offset += PAGE_SIZE) {
      const page = await this.client.request<EngagementEntry[]>(
        "GET",
        `${this.path(list)}?limit=${PAGE_SIZE}&offset=${offset}`,
      );
      // A change between two pages can shift a title into both.
      page.forEach((entry) => entries.set(entry.contentId, entry));
      if (page.length < PAGE_SIZE) {
        break;
      }
    }
    return [...entries.values()];
  }

  private emit(): void {
    this.version += 1;
    this.listeners.forEach((listener) => listener());
  }
}

/** What the viewer is told when a change was not confirmed. */
export function describeEngagementError(error: unknown): string {
  if (isProblem(error, 429)) {
    const minutes = Math.ceil((error.retryAfterSeconds ?? 0) / 60);
    return minutes > 0
      ? `Bạn thay đổi quá nhiều lần. Hãy thử lại sau ${minutes} phút.`
      : "Bạn thay đổi quá nhiều lần. Hãy thử lại sau ít phút.";
  }
  if (isProblem(error, 404)) {
    return "Nội dung này hiện không còn được phát hành.";
  }
  if (isProblem(error, 401)) {
    return "Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.";
  }
  return "Chưa lưu được thay đổi. Vui lòng thử lại.";
}
