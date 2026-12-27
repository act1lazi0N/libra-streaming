package com.libra.streaming.core.history.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What the play action of a title opens for one profile (RA06.4). A movie is its own only item; a series offers its
 * episodes in viewing order. The choice names an episode, never a right to play it: admission decides that.
 */
public final class PlayTargetRules {
    private PlayTargetRules() {}

    /** One movie or episode with the profile's history of it; {@code watchedAt} is null when it has none. */
    public record Item(UUID contentId, String title, boolean playable, boolean completed, long positionMs,
            Instant watchedAt) {
        /** The definition of continue watching: an item that was only opened has not been started. */
        boolean unfinished() { return !completed && positionMs > 0; }
    }

    /**
     * The first rule that finds a playable item wins: the unfinished one watched last; the next one not finished after
     * the one finished last; the first one not finished; the first one. Empty when nothing is playable.
     */
    public static Optional<Item> choose(List<Item> items) {
        var playable = items.stream().filter(Item::playable).toList();
        // The same tie-break as the history's own query, so that every list resumes at the same episode.
        var unfinished = playable.stream().filter(Item::unfinished)
                .max(Comparator.comparing(Item::watchedAt)
                        .thenComparing(item -> item.contentId().toString(), Comparator.reverseOrder()));
        if (unfinished.isPresent()) { return unfinished; }
        // The one finished last still marks the place when it can no longer be played.
        int place = items.stream().filter(Item::completed).max(Comparator.comparing(Item::watchedAt))
                .map(items::indexOf).orElse(-1);
        return items.subList(place + 1, items.size()).stream().filter(Item::playable)
                .filter(item -> !item.completed()).findFirst()
                .or(() -> playable.stream().filter(item -> !item.completed()).findFirst())
                .or(() -> playable.stream().findFirst());
    }
}
