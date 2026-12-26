package com.libra.streaming.core.integration.analytics;

import java.util.ArrayList;
import java.util.List;

/**
 * How a profile's unfinished titles and discovery titles share one list (RA06.3). Unfinished titles take at most 30%
 * of the requested places, rounded down. Places one group cannot fill go to the other, which is the only way
 * unfinished titles pass 30%; when both run out the list is short, never padded.
 */
final class BlendRules {
    /** Names these rules; it changes whenever the share or the order changes. */
    static final String VERSION = "blend-v1";
    private static final int UNFINISHED_PERCENT = 30;

    private BlendRules() {}

    /** Each group keeps its own order. Unfinished titles start at the first place and are spread evenly. */
    static <T> List<T> blend(List<T> unfinished, List<T> discovery, int limit) {
        int reserved = Math.min(unfinished.size(), limit * UNFINISHED_PERCENT / 100);
        int discovered = Math.min(discovery.size(), limit - reserved);
        int resumed = Math.min(unfinished.size(), limit - discovered);
        int places = resumed + discovered;
        List<T> blended = new ArrayList<>(places);
        int next = 0;
        for (int place = 0; place < places; place++) {
            // The places of the unfinished titles are floor(i * places / resumed): distinct, since places >= resumed.
            if (next < resumed && place == next * places / resumed) {
                blended.add(unfinished.get(next++));
            } else {
                blended.add(discovery.get(place - next));
            }
        }
        return blended;
    }
}
