"use client";

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useState,
  useSyncExternalStore,
  type ReactNode,
} from "react";
import { useProfiles } from "../session/profile-context";
import { useCoreClient } from "../session/session-context";
import { describeEngagementError, EngagementStore, type EngagementList } from "./store";

const EngagementContext = createContext<EngagementStore | null>(null);

/** Holds the selected profile's lists. A profile switch or sign-out starts an empty store in the same render. */
export function EngagementProvider({ children }: { children: ReactNode }) {
  const client = useCoreClient();
  const { selected, generation } = useProfiles();
  const profileId = selected?.id ?? null;
  const key = `${generation}|${profileId}`;
  const create = () => ({ key, store: profileId ? new EngagementStore(client, profileId) : null });
  const [held, setHeld] = useState(create);
  if (held.key !== key) {
    setHeld(create());
  }
  return <EngagementContext.Provider value={held.store}>{children}</EngagementContext.Provider>;
}

const NO_SUBSCRIPTION = () => () => undefined;
const NO_VERSION = () => 0;

/** The selected profile's lists, kept current; null without a profile. */
export function useEngagement(): EngagementStore | null {
  const store = useContext(EngagementContext);
  useSyncExternalStore(store?.subscribe ?? NO_SUBSCRIPTION, store?.getVersion ?? NO_VERSION, NO_VERSION);
  return store;
}

/** Reads the list again whenever a page that shows it opens, and for every new profile. */
export function useEngagementList(list: EngagementList): void {
  const store = useContext(EngagementContext);
  useEffect(() => {
    void store?.load(list);
  }, [store, list]);
}

export interface EngagementAction {
  /** The state Core is being asked for; null when no request is running. */
  pending: boolean | null;
  /** Why the last change made here failed; null once another one is tried here or confirmed anywhere. */
  error: string | null;
  run(present: boolean): Promise<boolean>;
}

/**
 * One title's change on one list. Whether a request is running is shared by every control of that title; the error
 * belongs to the control that was used, and to the profile it was used for.
 */
export function useEngagementAction(list: EngagementList, contentId: string): EngagementAction {
  const store = useEngagement();
  const [failure, setFailure] = useState<{ store: EngagementStore; at: number; message: string } | null>(null);
  const run = useCallback(
    async (present: boolean) => {
      if (!store) {
        return false;
      }
      setFailure(null);
      try {
        await store.set(list, contentId, present);
        return true;
      } catch (error) {
        setFailure({ store, at: store.confirmedChanges(), message: describeEngagementError(error) });
        return false;
      }
    },
    [store, list, contentId],
  );
  const stands = failure !== null && failure.store === store
    && store.changedSince(list, contentId, failure.at) === null;
  return {
    pending: store?.pending(list, contentId) ?? null,
    error: stands ? failure.message : null,
    run,
  };
}
