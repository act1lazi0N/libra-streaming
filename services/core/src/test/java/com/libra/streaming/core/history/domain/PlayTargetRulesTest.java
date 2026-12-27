package com.libra.streaming.core.history.domain;

import com.libra.streaming.core.history.domain.PlayTargetRules.Item;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class PlayTargetRulesTest {
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");

    /**
     * One word per episode in viewing order: {@code -} never opened, {@code o} opened only, {@code u} unfinished,
     * {@code f} finished, each with the minute it was watched; a leading {@code x} means it cannot be played now.
     */
    @ParameterizedTest(name = "[{0}] plays episode {1}")
    @CsvSource({
            // Nothing watched: the first episode, whichever comes first among the playable ones.
            "- - -, 1", "x- - -, 2", "o1 - -, 1", "- o5 -, 1",
            // An unfinished episode wins, the one watched last when there are several, before or after a finished one.
            "- u1 -, 2", "u1 u2 -, 2", "u2 u1 -, 1", "u1 f9 -, 1", "f9 - u1, 3", "f1 f2 u3, 3",
            // One that cannot be played gives way to the next rule that finds something.
            "u1 xu2 -, 1", "- xu2 -, 1", "f1 xu2 -, 3",
            // After the episode finished last comes the next one not finished, not the first gap.
            "f1 - -, 2", "f1 f2 -, 3", "- f5 -, 3", "- f5 f1 -, 4", "f1 o2 -, 2", "f1 x- -, 3",
            "f9 - f1 -, 2", "f1 - f9 -, 4",
            // The place holds when the episode that marks it is no longer playable.
            "- xf5 -, 3",
            // Nothing left after it: back to the first one not finished; everything finished starts again.
            "- f1 f2, 1", "f1 - f9, 2", "f1 x- f3 f4 -, 5", "f1 x- f3, 1", "f1 f2 f3, 1", "xf1 f2 f3, 2", "- - xf5, 1"
    })
    void aSeriesOffersTheEpisodeTheProfileShouldWatchNext(String history, int expected) {
        var episodes = episodes(history);
        var chosen = PlayTargetRules.choose(episodes);
        assertThat(chosen).contains(episodes.get(expected - 1));
        assertThat(chosen.orElseThrow().playable()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"-", "o1", "u1", "f1"})
    void aMovieIsItsOwnTarget(String history) {
        var movie = episodes(history);
        assertThat(PlayTargetRules.choose(movie)).contains(movie.getFirst());
    }

    @ParameterizedTest
    @CsvSource({"''", "x-", "xu1 xf2 x-"})
    void nothingPlayableHasNoTarget(String history) {
        assertThat(PlayTargetRules.choose(episodes(history))).isEmpty();
    }

    /** PostgreSQL orders UUIDs by their bytes, {@code UUID.compareTo} by signed halves: these two disagree. */
    @Test void episodesWatchedAtTheSameInstantResumeAsTheHistoryQueryDoes() {
        var low = new Item(UUID.fromString("10000000-0000-4000-8000-000000000000"), "Low", true, false, 5, START);
        var high = new Item(UUID.fromString("f0000000-0000-4000-8000-000000000000"), "High", true, false, 5, START);
        assertThat(high.contentId()).isLessThan(low.contentId());
        assertThat(PlayTargetRules.choose(List.of(high, low))).contains(low);
        assertThat(PlayTargetRules.choose(List.of(low, high))).contains(low);
    }

    private static List<Item> episodes(String history) {
        var items = new ArrayList<Item>();
        for (String word : history.isBlank() ? new String[0] : history.split(" ")) {
            boolean playable = !word.startsWith("x");
            String state = playable ? word : word.substring(1);
            char kind = state.charAt(0);
            items.add(new Item(new UUID(0, items.size() + 1), "Episode " + (items.size() + 1), playable, kind == 'f',
                    kind == 'u' ? 5_000 : kind == 'f' ? 120_000 : 0,
                    kind == '-' ? null : START.plusSeconds(60L * Integer.parseInt(state.substring(1)))));
        }
        return items;
    }
}
