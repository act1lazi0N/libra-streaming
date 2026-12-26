package com.libra.streaming.core.history.application;

import com.libra.streaming.core.identity.IdentityPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface HistoryOperations {
    long opened(UUID profileId, UUID contentId, UUID sessionId, long durationMs);

    void accepted(UUID sessionId, long positionMs, long durationMs, Instant now);

    List<HistoryView> list(IdentityPrincipal actor, UUID profileId, boolean continuing, int limit, int offset);

    void clear(IdentityPrincipal actor, UUID profileId, UUID contentId);

    /**
     * Continue watching by title (RA06.3), latest first: a movie, or a series with its latest unfinished episode. Only
     * what can be resumed now (published under published parents, READY media).
     */
    List<UnfinishedTitle> unfinishedTitles(UUID profileId);

    /** The movies the profile finished, and the series of which it finished every episode that can be played now. */
    Set<UUID> finishedTitles(UUID profileId);

    record HistoryView(UUID contentId, String title, long positionMs, long durationMs,
            boolean completed, Instant updatedAt) {}

    /** {@code contentId} is the movie itself or the episode to resume; title, position and duration are its own. */
    record UnfinishedTitle(UUID titleId, UUID contentId, String title, long positionMs, long durationMs,
            Instant updatedAt) {}
}
