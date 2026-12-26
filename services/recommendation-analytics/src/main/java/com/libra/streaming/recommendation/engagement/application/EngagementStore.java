package com.libra.streaming.recommendation.engagement.application;

import com.libra.streaming.recommendation.ingestion.domain.EngagementChange;
import com.libra.streaming.recommendation.ingestion.domain.EventRejection;
import java.util.Set;
import java.util.UUID;

/** The latest applied change per profile, list and title (RA06.1). Joins the caller's transaction. */
public interface EngagementStore {
    enum Write {
        APPLIED,
        /** The stored change of this profile, list and title has the same or a higher version. */
        STALE,
        /** The profile is deleted; its lists are gone and nothing brings them back. */
        TOMBSTONED
    }

    /**
     * Records the change unless a change of the same profile, list and title with the same or a higher version is
     * stored, or the profile is tombstoned. Holds the profile's shared lock until commit, so a concurrent tombstone
     * either commits first (and the change is ignored) or erases the row after.
     *
     * @throws EventRejection EVENT_CONFLICT when the profile belongs to another account, or when Core reused a version
     *         for a different change of the same title and list
     */
    Write record(EngagementChange change);

    /** Titles currently on {@code list} for the profile; empty for another account. */
    Set<UUID> titles(UUID accountId, UUID profileId, EngagementChange.TitleList list);
}
