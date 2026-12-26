package com.libra.streaming.recommendation.bootstrap.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.libra.streaming.recommendation.bootstrap.application.Bootstrap;
import com.libra.streaming.recommendation.bootstrap.application.BootstrapProgress;
import com.libra.streaming.recommendation.bootstrap.domain.BootstrapSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** RA06.1 review finding R4: an operator sees which bootstrap source holds the checkpoints back. */
class BootstrapRunnerTest {
    @Test
    void publishesOneCompletionGaugePerSourceAndNaNWhenProgressCannotBeRead() {
        Map<BootstrapSource, Boolean> completed = new EnumMap<>(BootstrapSource.class);
        boolean[] unavailable = {false};
        var progress = new BootstrapProgress() {
            @Override public Position start(long generation, BootstrapSource source, Instant at) {
                throw new UnsupportedOperationException();
            }
            @Override public void advance(long generation, BootstrapSource source, String cursor, long applied,
                    long rejected, boolean done, Instant at) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<Position> find(long generation, BootstrapSource source) {
                assertThat(generation).isEqualTo(7);
                if (unavailable[0]) { throw new IllegalStateException("database down"); }
                return Optional.ofNullable(completed.get(source)).map(done -> new Position("c", 1, 0, done));
            }
        };
        var bootstrap = new Bootstrap(null, progress, null, null, null, null, Clock.systemUTC());
        var registry = new SimpleMeterRegistry();
        new BootstrapRunner(bootstrap, new BootstrapProperties(false, null, "", "", "", 7, 200), registry);

        completed.put(BootstrapSource.PROFILES, true);
        completed.put(BootstrapSource.CATALOG, true);
        completed.put(BootstrapSource.PLAYBACK, true);
        completed.put(BootstrapSource.ENGAGEMENT, false);
        for (BootstrapSource source : BootstrapSource.values()) {
            double value = registry.get("libra.analytics.bootstrap.source.completed").tag("source", source.name())
                    .gauge().value();
            assertThat(value).as(source.name()).isEqualTo(source == BootstrapSource.ENGAGEMENT ? 0.0 : 1.0);
        }
        completed.remove(BootstrapSource.ENGAGEMENT);
        assertThat(registry.get("libra.analytics.bootstrap.source.completed").tag("source", "ENGAGEMENT").gauge().value())
                .isZero();
        unavailable[0] = true;
        assertThat(registry.get("libra.analytics.bootstrap.source.completed").tag("source", "PLAYBACK").gauge().value())
                .isNaN();
    }
}
