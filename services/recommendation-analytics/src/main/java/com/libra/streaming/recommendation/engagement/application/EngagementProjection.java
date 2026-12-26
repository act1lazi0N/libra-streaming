package com.libra.streaming.recommendation.engagement.application;

import com.libra.streaming.recommendation.ingestion.domain.EngagementChange;
import java.util.Objects;

/**
 * Applies {@code core.engagement.v1} (RA06.1): the highest version wins per profile, list and title, so a retried,
 * redriven, replayed or reordered event never undoes a later change, and an old removal never overrides a newer add.
 * Duplicates never reach this class; the intake's receipt stops them in the same transaction.
 */
public class EngagementProjection {
    private final EngagementStore store;

    public EngagementProjection(EngagementStore store) { this.store = Objects.requireNonNull(store, "store"); }

    public EngagementStore.Write apply(EngagementChange change) { return store.record(change); }
}
