package com.libra.streaming.core.history.application;

import com.libra.streaming.core.history.domain.PlayTargetRules;
import com.libra.streaming.core.history.domain.ResumeState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface HistoryStore {
    ResumeState previous(UUID profileId, UUID contentId);

    void opened(UUID profileId, UUID contentId, UUID sessionId, long positionMs, long durationMs, Instant now);

    void accepted(UUID sessionId, long positionMs, boolean completed, Instant now);

    boolean owned(UUID accountId, UUID profileId);

    List<HistoryOperations.HistoryView> list(UUID profileId, boolean continuing, int limit, int offset);

    void clear(UUID profileId, UUID contentId);

    List<HistoryOperations.UnfinishedTitle> unfinishedTitles(UUID profileId);

    Set<UUID> finishedTitles(UUID profileId);

    /** By title, in viewing order: the movie, or every episode of the series, playable now or not. */
    Map<UUID, List<PlayTargetRules.Item>> playItems(UUID profileId, List<UUID> titleIds);
}
