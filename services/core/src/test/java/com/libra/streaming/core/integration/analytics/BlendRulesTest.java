package com.libra.streaming.core.integration.analytics;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class BlendRulesTest {
    /** Unfinished titles are U0, U1, ... and discovery titles D0, D1, ... in the order the group gives them. */
    private static List<String> blend(int unfinished, int discovery, int limit) {
        return BlendRules.blend(titles("U", unfinished), titles("D", discovery), limit);
    }

    private static List<String> titles(String group, int count) {
        return IntStream.range(0, count).mapToObj(i -> group + i).toList();
    }

    private static List<String> of(String group, List<String> blended) {
        return blended.stream().filter(title -> title.startsWith(group)).toList();
    }

    @ParameterizedTest
    @CsvSource({"1,0", "3,0", "4,1", "6,1", "7,2", "9,2", "10,3", "12,3", "13,3", "14,4", "16,4", "17,5", "19,5", "20,6"})
    void unfinishedTitlesTakeAtMostThirtyPercentRoundedDown(int limit, int expected) {
        var blended = blend(20, 20, limit);
        assertThat(blended).hasSize(limit);
        assertThat(of("U", blended)).hasSize(expected);
    }

    @Test void unfinishedTitlesStartTheListAndAreSpreadEvenly() {
        assertThat(blend(20, 20, 12)).containsExactly(
                "U0", "D0", "D1", "D2", "U1", "D3", "D4", "D5", "U2", "D6", "D7", "D8");
        assertThat(blend(20, 20, 10)).containsExactly("U0", "D0", "D1", "U1", "D2", "D3", "U2", "D4", "D5", "D6");
    }

    @Test void placesOneGroupCannotFillGoToTheOther() {
        assertThat(blend(1, 20, 12)).hasSize(12).startsWith("U0", "D0").endsWith("D10");
        assertThat(blend(0, 20, 5)).containsExactly("D0", "D1", "D2", "D3", "D4");
        // Discovery running short is the only way past 30%.
        assertThat(blend(9, 2, 10)).containsExactly("U0", "U1", "U2", "U3", "D0", "U4", "U5", "U6", "U7", "D1");
        assertThat(blend(9, 0, 4)).containsExactly("U0", "U1", "U2", "U3");
        assertThat(blend(2, 0, 1)).containsExactly("U0");
    }

    @Test void nothingIsPaddedWhenBothGroupsRunOut() {
        assertThat(blend(2, 3, 12)).containsExactly("U0", "D0", "U1", "D1", "D2");
        assertThat(blend(0, 0, 12)).isEmpty();
    }

    @Test void everyCombinationKeepsTheRules() {
        for (int limit = 1; limit <= 20; limit++) {
            for (int u = 0; u <= 21; u++) {
                for (int d = 0; d <= 21; d++) {
                    String input = "limit " + limit + ", unfinished " + u + ", discovery " + d;
                    var blended = blend(u, d, limit);
                    var unfinished = of("U", blended);
                    var discovery = of("D", blended);
                    assertThat(blended).as(input).hasSize(Math.min(limit, u + d)).doesNotHaveDuplicates();
                    // The best of each group, in its own order.
                    assertThat(unfinished).as(input).isEqualTo(titles("U", unfinished.size()));
                    assertThat(discovery).as(input).isEqualTo(titles("D", discovery.size()));
                    if (unfinished.size() * 10 > limit * 3) { assertThat(discovery).as(input).hasSize(d); }
                    if (discovery.size() < d) { assertThat(unfinished).as(input).hasSize(Math.min(u, limit * 3 / 10)); }
                    if (!unfinished.isEmpty()) { assertThat(blended.getFirst()).as(input).isEqualTo("U0"); }
                }
            }
        }
    }
}
