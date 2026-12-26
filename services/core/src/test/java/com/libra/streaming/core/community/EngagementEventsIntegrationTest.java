package com.libra.streaming.core.community;

import com.libra.streaming.core.TestIdentityProperties;
import com.libra.streaming.core.api.DomainException;
import com.libra.streaming.core.catalog.*;
import com.libra.streaming.core.events.infrastructure.EventEnvelope;
import com.libra.streaming.core.identity.*;
import com.libra.streaming.core.profiles.infrastructure.ProfileService;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static com.libra.streaming.core.catalog.CatalogModels.*;
import static org.assertj.core.api.Assertions.*;

/**
 * RA06.1/RA06.2: every real change of a profile's watchlist or "not interested" list appends exactly one
 * {@code core.engagement.v1} event at the profile's next version, in the transaction of the change. Real PostgreSQL and
 * real HTTP; the outbox and counter rows are read straight from the database.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(EngagementEventsIntegrationTest.TimeConfiguration.class)
class EngagementEventsIntegrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("engagement_test").withUsername("engagement_test").withPassword(UUID.randomUUID().toString());
    @DynamicPropertySource static void infrastructure(DynamicPropertyRegistry registry) {
        TestIdentityProperties.register(registry);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:1");
    }
    @TestConfiguration static class TimeConfiguration {
        @Bean @Primary MutableClock engagementClock() { return new MutableClock(); }
    }
    static final class MutableClock extends Clock {
        private Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        synchronized void reset() { now = Instant.now().truncatedTo(ChronoUnit.SECONDS); }
        synchronized void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public synchronized Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
    /** One outbox row of {@code core.engagement.v1}. */
    record Event(String type, long version, UUID correlationId, Instant occurredAt, UUID aggregateId, JsonNode payload) {}

    @Autowired JdbcTemplate jdbc;
    @Autowired WatchlistService watchlist;
    @Autowired HiddenTitleService hidden;
    @Autowired CatalogService catalog;
    @Autowired MediaProjectionService media;
    @Autowired ProfileService profiles;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper mapper;
    @Autowired JwtEncoder encoder;
    @Autowired MutableClock clock;
    @LocalServerPort int port;
    IdentityPrincipal viewer;
    IdentityPrincipal admin;
    UUID profile;
    HttpClient http;

    @BeforeEach void setup() {
        clock.reset();
        viewer = actor("USER"); admin = actor("ADMIN");
        profile = profiles.list(viewer).getFirst().id();
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }
    @AfterEach void close() { http.close(); }

    @Test void watchlistEmitsOneEventPerRealChangeAtTheNextProfileVersion() {
        var movie = movie();
        UUID addCorrelation = UUID.randomUUID(); UUID removeCorrelation = UUID.randomUUID();
        Instant at = clock.instant();
        watchlist.add(viewer, profile, movie.id(), addCorrelation);
        assertThat(events(profile)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("WatchlistItemAdded");
            assertThat(event.version()).isEqualTo(1);
            assertThat(event.aggregateId()).isEqualTo(profile);
            assertThat(event.correlationId()).isEqualTo(addCorrelation);
            assertThat(event.occurredAt()).isEqualTo(at);
            assertPayload(event, profile, movie.id());
        });
        assertThat(counter(profile)).isEqualTo(1L);
        // Adding a present title changes nothing: no event, no version, whatever the correlation id.
        watchlist.add(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(events(profile)).hasSize(1);
        assertThat(counter(profile)).isEqualTo(1L);

        watchlist.remove(viewer, profile, movie.id(), removeCorrelation);
        assertThat(events(profile)).hasSize(2);
        assertThat(events(profile).get(1)).satisfies(event -> {
            assertThat(event.type()).isEqualTo("WatchlistItemRemoved");
            assertThat(event.version()).isEqualTo(2);
            assertThat(event.correlationId()).isEqualTo(removeCorrelation);
            assertPayload(event, profile, movie.id());
        });
        assertThat(counter(profile)).isEqualTo(2L);
        // Removing an absent title likewise.
        watchlist.remove(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(events(profile)).hasSize(2);
        assertThat(counter(profile)).isEqualTo(2L);
        // Adding it again is a new change at the next version.
        watchlist.add(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(events(profile)).extracting(Event::version).containsExactly(1L, 2L, 3L);
        assertThat(events(profile)).extracting(Event::type)
                .containsExactly("WatchlistItemAdded", "WatchlistItemRemoved", "WatchlistItemAdded");
    }

    @Test void hiddenTitlesEmitTheirOwnEventsAndShareOneVersionSequenceWithTheWatchlist() {
        var first = movie(); var second = movie();
        var other = profiles.create(viewer, "Second", UUID.randomUUID()).id();
        UUID hideCorrelation = UUID.randomUUID(); UUID unhideCorrelation = UUID.randomUUID();
        Instant at = clock.instant();
        hidden.hide(viewer, profile, first.id(), hideCorrelation);
        assertThat(events(profile)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("TitleHidden");
            assertThat(event.version()).isEqualTo(1);
            assertThat(event.aggregateId()).isEqualTo(profile);
            assertThat(event.correlationId()).isEqualTo(hideCorrelation);
            assertThat(event.occurredAt()).isEqualTo(at);
            assertPayload(event, profile, first.id());
        });
        hidden.hide(viewer, profile, first.id(), UUID.randomUUID());
        assertThat(events(profile)).hasSize(1);
        assertThat(counter(profile)).isEqualTo(1L);

        watchlist.add(viewer, profile, second.id(), UUID.randomUUID());
        hidden.unhide(viewer, profile, first.id(), unhideCorrelation);
        watchlist.remove(viewer, profile, second.id(), UUID.randomUUID());
        assertThat(events(profile)).extracting(Event::version).containsExactly(1L, 2L, 3L, 4L);
        assertThat(events(profile)).extracting(Event::type)
                .containsExactly("TitleHidden", "WatchlistItemAdded", "TitleUnhidden", "WatchlistItemRemoved");
        assertThat(events(profile).get(2).correlationId()).isEqualTo(unhideCorrelation);
        assertPayload(events(profile).get(2), profile, first.id());
        assertPayload(events(profile).get(3), profile, second.id());
        // Unhiding a title that is not hidden changes nothing.
        hidden.unhide(viewer, profile, first.id(), UUID.randomUUID());
        assertThat(events(profile)).hasSize(4);
        assertThat(counter(profile)).isEqualTo(4L);

        // Another profile of the same account has its own sequence starting at 1.
        assertThat(events(other)).isEmpty();
        assertThat(counter(other)).isNull();
        hidden.hide(viewer, other, first.id(), UUID.randomUUID());
        watchlist.add(viewer, other, first.id(), UUID.randomUUID());
        assertThat(events(other)).extracting(Event::version).containsExactly(1L, 2L);
        assertThat(events(other).getFirst().payload().path("profileId").asString()).isEqualTo(other.toString());
        assertThat(counter(other)).isEqualTo(2L);
        assertThat(counter(profile)).isEqualTo(4L);
    }

    @Test void concurrentDoubleAddOrDoubleHideProducesExactlyOneEvent() throws Exception {
        var movie = movie();
        race(() -> { watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()); return true; },
                () -> { watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()); return true; });
        assertThat(events(profile)).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("WatchlistItemAdded"); assertThat(event.version()).isEqualTo(1);
        });
        race(() -> { hidden.hide(viewer, profile, movie.id(), UUID.randomUUID()); return true; },
                () -> { hidden.hide(viewer, profile, movie.id(), UUID.randomUUID()); return true; });
        assertThat(events(profile)).extracting(Event::type).containsExactly("WatchlistItemAdded", "TitleHidden");
        assertThat(events(profile)).extracting(Event::version).containsExactly(1L, 2L);
        assertThat(counter(profile)).isEqualTo(2L);
        // A hide racing a watchlist change of the same profile still yields gap-free, distinct versions.
        var other = movie();
        race(() -> { hidden.hide(viewer, profile, other.id(), UUID.randomUUID()); return true; },
                () -> { watchlist.add(viewer, profile, other.id(), UUID.randomUUID()); return true; });
        assertThat(events(profile)).extracting(Event::version).containsExactly(1L, 2L, 3L, 4L);
        assertThat(counter(profile)).isEqualTo(4L);
    }

    /** Review finding: an add and a remove of the same title racing must leave events that replay to the table. */
    @Test void addAndRemoveOfTheSameTitleRacingLeaveEventsThatReplayToTheTable() throws Exception {
        var movie = movie();
        for (int round = 0; round < 8; round++) {
            if (round % 2 == 1) { watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()); }
            race(() -> { watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()); return true; },
                    () -> { watchlist.remove(viewer, profile, movie.id(), UUID.randomUUID()); return true; });
            var all = events(profile);
            assertThat(all).extracting(Event::version)
                    .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, all.size()).boxed().toList());
            boolean present = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM watchlist_entries WHERE profile_id = ? AND content_id = ?)
                    """, Boolean.class, profile, movie.id()));
            // Folding the events in version order gives exactly the stored state.
            boolean replayed = false;
            for (Event event : all) { replayed = event.type().equals("WatchlistItemAdded"); }
            assertThat(replayed).as("round %d", round).isEqualTo(present);
            assertThat(counter(profile)).isEqualTo((long) all.size());
        }
    }

    /** Review finding R1: real changes are budgeted per account; a refused change leaves nothing behind. */
    @Test void realChangesAreBudgetedPerAccountAndARefusedChangeLeavesNothing() {
        var movie = movie();
        for (int change = 0; change < EngagementEvents.MAX_CHANGES; change++) {
            if (change % 2 == 0) { watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()); }
            else { watchlist.remove(viewer, profile, movie.id(), UUID.randomUUID()); }
        }
        assertThat(events(profile)).hasSize(EngagementEvents.MAX_CHANGES);
        // A request that changes nothing is not a change and is not refused.
        watchlist.remove(viewer, profile, movie.id(), UUID.randomUUID());
        assertThatThrownBy(() -> watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()))
                .isInstanceOfSatisfying(IdentityException.class, refused -> {
                    assertThat(refused.status()).isEqualTo(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(refused.code()).isEqualTo("RATE_LIMITED");
                    assertThat(refused.retryAfterSeconds()).isPositive();
                });
        assertThatThrownBy(() -> hidden.hide(viewer, profile, movie.id(), UUID.randomUUID()))
                .isInstanceOf(IdentityException.class);
        assertThat(events(profile)).hasSize(EngagementEvents.MAX_CHANGES);
        assertThat(counter(profile)).isEqualTo((long) EngagementEvents.MAX_CHANGES);
        assertThat(watchlist.list(viewer, profile, 20, 0)).isEmpty();
        assertThat(hidden.list(viewer, profile, 20, 0)).isEmpty();
        // Another account has its own budget.
        var neighbour = actor("USER");
        var neighbourProfile = profiles.list(neighbour).getFirst().id();
        hidden.hide(neighbour, neighbourProfile, movie.id(), UUID.randomUUID());
        assertThat(events(neighbourProfile)).hasSize(1);
        // After the window the account may change its lists again, at the next version.
        clock.advance(EngagementEvents.WINDOW.toSeconds() + 1);
        watchlist.add(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(events(profile)).last().extracting(Event::version).isEqualTo((long) EngagementEvents.MAX_CHANGES + 1);
    }

    @Test void hideRulesOwnershipKindAndPublication() {
        var movie = movie();
        var series = publish(create(Kind.SERIES, null, null));
        var season = publish(create(Kind.SEASON, series.id(), 1));
        var episode = publish(ready(create(Kind.EPISODE, season.id(), 1)));
        var draft = create(Kind.MOVIE, null, null);
        var unpublished = movie();
        catalog.unpublish(admin, unpublished.id(), new Version(unpublished.version()), UUID.randomUUID());

        assertThatThrownBy(() -> hidden.hide(admin, profile, movie.id(), UUID.randomUUID())).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> hidden.unhide(admin, profile, movie.id(), UUID.randomUUID())).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> hidden.list(admin, profile, 20, 0)).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> hidden.hide(viewer, profile, season.id(), UUID.randomUUID())).hasMessage("INVALID_REQUEST");
        assertThatThrownBy(() -> hidden.hide(viewer, profile, episode.id(), UUID.randomUUID())).hasMessage("INVALID_REQUEST");
        assertThatThrownBy(() -> hidden.hide(viewer, profile, draft.id(), UUID.randomUUID())).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> hidden.hide(viewer, profile, unpublished.id(), UUID.randomUUID())).hasMessage("NOT_FOUND");
        assertThatThrownBy(() -> hidden.hide(viewer, profile, UUID.randomUUID(), UUID.randomUUID())).hasMessage("NOT_FOUND");
        assertThat(events(profile)).isEmpty();
        assertThat(counter(profile)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hidden_titles WHERE profile_id = ?", Integer.class, profile)).isZero();
    }

    @Test void listHoldsOnlyPublishedHiddenTitlesNewestFirstAndUnhideSurvivesUnpublication() {
        var oldest = movie(); var vanishing = movie(); var series = publish(create(Kind.SERIES, null, null));
        hidden.hide(viewer, profile, oldest.id(), UUID.randomUUID());
        Instant oldestAt = clock.instant();
        clock.advance(1);
        hidden.hide(viewer, profile, vanishing.id(), UUID.randomUUID());
        clock.advance(1);
        hidden.hide(viewer, profile, series.id(), UUID.randomUUID());
        Instant newestAt = clock.instant();
        assertThat(hidden.list(viewer, profile, 20, 0)).extracting(HiddenTitleService.Entry::contentId)
                .containsExactly(series.id(), vanishing.id(), oldest.id());
        var page = hidden.list(viewer, profile, 20, 0);
        assertThat(page.getFirst()).isEqualTo(new HiddenTitleService.Entry(series.id(), "SERIES", "Title", newestAt));
        assertThat(page.getLast()).isEqualTo(new HiddenTitleService.Entry(oldest.id(), "MOVIE", "Title", oldestAt));
        assertThat(hidden.list(viewer, profile, 1, 1)).extracting(HiddenTitleService.Entry::contentId).containsExactly(vanishing.id());

        catalog.unpublish(admin, vanishing.id(), new Version(vanishing.version()), UUID.randomUUID());
        assertThat(hidden.list(viewer, profile, 20, 0)).extracting(HiddenTitleService.Entry::contentId)
                .containsExactly(series.id(), oldest.id());
        // The row stays, and undo still works for the now unpublished title and still emits its event.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hidden_titles WHERE profile_id = ?", Integer.class, profile)).isEqualTo(3);
        UUID correlation = UUID.randomUUID();
        hidden.unhide(viewer, profile, vanishing.id(), correlation);
        assertThat(events(profile)).hasSize(4);
        assertThat(events(profile).getLast()).satisfies(event -> {
            assertThat(event.type()).isEqualTo("TitleUnhidden"); assertThat(event.version()).isEqualTo(4);
            assertThat(event.correlationId()).isEqualTo(correlation);
            assertPayload(event, profile, vanishing.id());
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hidden_titles WHERE profile_id = ?", Integer.class, profile)).isEqualTo(2);
        assertThatThrownBy(() -> hidden.list(viewer, profile, 0, 0)).hasMessage("INVALID_REQUEST");
    }

    @Test void watchlistAndHiddenListAreIndependent() {
        var movie = movie();
        watchlist.add(viewer, profile, movie.id(), UUID.randomUUID());
        hidden.hide(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(watchlist.list(viewer, profile, 20, 0)).extracting(WatchlistService.Entry::contentId).containsExactly(movie.id());
        assertThat(hidden.list(viewer, profile, 20, 0)).extracting(HiddenTitleService.Entry::contentId).containsExactly(movie.id());
        watchlist.remove(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(watchlist.list(viewer, profile, 20, 0)).isEmpty();
        assertThat(hidden.list(viewer, profile, 20, 0)).extracting(HiddenTitleService.Entry::contentId).containsExactly(movie.id());
        watchlist.add(viewer, profile, movie.id(), UUID.randomUUID());
        hidden.unhide(viewer, profile, movie.id(), UUID.randomUUID());
        assertThat(hidden.list(viewer, profile, 20, 0)).isEmpty();
        assertThat(watchlist.list(viewer, profile, 20, 0)).extracting(WatchlistService.Entry::contentId).containsExactly(movie.id());
    }

    @Test void failedRequestsLeaveNoEventAndNoCounterChange() {
        var movie = movie();
        hidden.hide(viewer, profile, movie.id(), UUID.randomUUID());
        var draft = create(Kind.MOVIE, null, null);
        long outbox = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE topic = 'core.engagement.v1'", Long.class);
        assertThatThrownBy(() -> hidden.hide(viewer, profile, draft.id(), UUID.randomUUID())).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> watchlist.add(viewer, profile, draft.id(), UUID.randomUUID())).isInstanceOf(DomainException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE topic = 'core.engagement.v1'", Long.class)).isEqualTo(outbox);
        assertThat(events(profile)).hasSize(1);
        assertThat(counter(profile)).isEqualTo(1L);
        // A database failure after the change rolls the change, the event and the counter back together.
        jdbc.execute("ALTER TABLE outbox_events ADD CONSTRAINT test_engagement_failure CHECK (event_type <> 'WatchlistItemAdded') NOT VALID");
        try {
            assertThatThrownBy(() -> watchlist.add(viewer, profile, movie.id(), UUID.randomUUID()))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally { jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_engagement_failure"); }
        assertThat(watchlist.list(viewer, profile, 20, 0)).isEmpty();
        assertThat(events(profile)).hasSize(1);
        assertThat(counter(profile)).isEqualTo(1L);
    }

    @Test void deletingTheProfileRemovesItsHiddenTitlesAndCounterButNotItsOutboxHistory() {
        var movie = movie();
        var doomed = profiles.create(viewer, "Doomed", UUID.randomUUID());
        hidden.hide(viewer, doomed.id(), movie.id(), UUID.randomUUID());
        watchlist.add(viewer, doomed.id(), movie.id(), UUID.randomUUID());
        assertThat(counter(doomed.id())).isEqualTo(2L);
        profiles.delete(viewer, doomed.id(), doomed.version(), UUID.randomUUID());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hidden_titles WHERE profile_id = ?", Integer.class, doomed.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watchlist_entries WHERE profile_id = ?", Integer.class, doomed.id())).isZero();
        assertThat(counter(doomed.id())).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_engagement WHERE profile_id = ?", Integer.class, doomed.id())).isZero();
        assertThat(events(doomed.id())).extracting(Event::version).containsExactly(1L, 2L);
    }

    @Test void httpHidesAndUnhidesWithCsrfAndPropagatesTheRequestCorrelationId() throws Exception {
        var movie = movie();
        String base = "/v1/profiles/" + profile + "/hidden-titles";
        String path = base + "/" + movie.id();
        // CSRF, authentication and ownership are enforced before anything changes.
        assertThat(request(viewer, "PUT", path, false, null).statusCode()).isEqualTo(403);
        assertThat(request(viewer, "DELETE", path, false, null).statusCode()).isEqualTo(403);
        assertThat(request(null, "PUT", path, true, null).statusCode()).isEqualTo(401);
        assertThat(request(null, "GET", base, false, null).statusCode()).isEqualTo(401);
        assertThat(request(admin, "PUT", path, true, null).statusCode()).isEqualTo(404);
        assertThat(request(admin, "GET", base, false, null).statusCode()).isEqualTo(404);
        assertThat(events(profile)).isEmpty();

        UUID hide = UUID.randomUUID();
        var put = request(viewer, "PUT", path, true, hide);
        assertThat(put.statusCode()).isEqualTo(204);
        assertThat(put.headers().firstValue("X-Correlation-ID")).hasValue(hide.toString());
        var list = request(viewer, "GET", base, false, null);
        assertThat(list.statusCode()).isEqualTo(200);
        var items = mapper.readTree(list.body());
        assertThat(items.size()).isEqualTo(1);
        assertThat(items.get(0).propertyNames()).containsExactlyInAnyOrder("contentId", "kind", "title", "hiddenAt");
        assertThat(items.get(0).path("contentId").asString()).isEqualTo(movie.id().toString());
        assertThat(items.get(0).path("kind").asString()).isEqualTo("MOVIE");
        assertThat(items.get(0).path("title").asString()).isEqualTo("Title");
        assertThat(request(viewer, "GET", base + "?limit=101", false, null).statusCode()).isEqualTo(400);
        assertThat(request(viewer, "PUT", path, true, null).statusCode()).isEqualTo(204);

        UUID unhide = UUID.randomUUID();
        assertThat(request(viewer, "DELETE", path, true, unhide).statusCode()).isEqualTo(204);
        // Deleting again, and hiding something Core does not show, are idempotent / not found without events.
        assertThat(request(viewer, "DELETE", path, true, null).statusCode()).isEqualTo(204);
        assertThat(request(viewer, "PUT", base + "/" + UUID.randomUUID(), true, null).statusCode()).isEqualTo(404);
        assertThat(mapper.readTree(request(viewer, "GET", base, false, null).body()).size()).isZero();

        assertThat(events(profile)).hasSize(2);
        assertThat(events(profile).get(0)).satisfies(event -> {
            assertThat(event.type()).isEqualTo("TitleHidden"); assertThat(event.version()).isEqualTo(1);
            assertThat(event.correlationId()).isEqualTo(hide);
            assertPayload(event, profile, movie.id());
        });
        assertThat(events(profile).get(1)).satisfies(event -> {
            assertThat(event.type()).isEqualTo("TitleUnhidden"); assertThat(event.version()).isEqualTo(2);
            assertThat(event.correlationId()).isEqualTo(unhide);
        });
        // The watchlist routes use the same correlation id source.
        UUID watch = UUID.randomUUID();
        assertThat(request(viewer, "PUT", "/v1/profiles/" + profile + "/watchlist/" + movie.id(), true, watch).statusCode()).isEqualTo(204);
        assertThat(events(profile).getLast().type()).isEqualTo("WatchlistItemAdded");
        assertThat(events(profile).getLast().correlationId()).isEqualTo(watch);
        assertThat(events(profile).getLast().version()).isEqualTo(3);
        // Without a header Core generates one and answers with the very id the event carries.
        var generated = request(viewer, "DELETE", "/v1/profiles/" + profile + "/watchlist/" + movie.id(), true, null);
        assertThat(generated.statusCode()).isEqualTo(204);
        assertThat(events(profile).getLast().type()).isEqualTo("WatchlistItemRemoved");
        assertThat(events(profile).getLast().correlationId().toString())
                .isEqualTo(generated.headers().firstValue("X-Correlation-ID").orElseThrow());
    }

    private void assertPayload(Event event, UUID profileId, UUID contentId) {
        assertThat(event.payload().propertyNames()).containsExactlyInAnyOrder("accountId", "profileId", "contentId");
        assertThat(event.payload().path("accountId").asString()).isEqualTo(viewer.accountId().toString());
        assertThat(event.payload().path("profileId").asString()).isEqualTo(profileId.toString());
        assertThat(event.payload().path("contentId").asString()).isEqualTo(contentId.toString());
    }
    private List<Event> events(UUID profileId) {
        return jdbc.query("""
                SELECT event_type, aggregate_version, correlation_id, occurred_at, aggregate_id, payload::text AS payload
                FROM outbox_events WHERE topic = 'core.engagement.v1' AND aggregate_id = ? ORDER BY aggregate_version
                """, (rs, row) -> new Event(rs.getString("event_type"), rs.getLong("aggregate_version"),
                rs.getObject("correlation_id", UUID.class), rs.getTimestamp("occurred_at").toInstant(),
                rs.getObject("aggregate_id", UUID.class), mapper.readTree(rs.getString("payload"))), profileId);
    }
    private Long counter(UUID profileId) {
        return jdbc.queryForList("SELECT version FROM profile_engagement WHERE profile_id = ?", Long.class, profileId)
                .stream().findFirst().orElse(null);
    }
    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return first.call(); });
            var b = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }
    private IdentityPrincipal actor(String role) {
        UUID id = UUID.randomUUID(); UUID sid = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_accounts(id, email, display_name, password_hash, role, email_verified) VALUES (?, ?, 'Viewer', 'inert-fixture', ?, true)",
                id, id + "@example.test", role);
        new TransactionTemplate(transactions).executeWithoutResult(status -> profiles.initialize(id, "Viewer"));
        jdbc.update("INSERT INTO identity_sessions(id, account_id, created_at, expires_at) VALUES (?, ?, ?, ?)", sid,
                id, Timestamp.from(clock.instant().minusSeconds(60)), Timestamp.from(clock.instant().plusSeconds(3600)));
        return new IdentityPrincipal(id, sid, role, true);
    }
    private AdminView create(Kind kind, UUID parent, Integer ordinal) {
        return catalog.create(admin, new Create(kind, parent, ordinal,
                new Metadata("Title", "Description", List.of("drama"), 2026, "en", List.of(), List.of(), Tier.FREE)));
    }
    private AdminView movie() { return publish(ready(create(Kind.MOVIE, null, null))); }
    private AdminView publish(AdminView content) { return catalog.publish(admin, content.id(), new Version(content.version()), UUID.randomUUID()); }
    private AdminView ready(AdminView content) {
        content = catalog.bind(admin, content.id(), new Bind(content.version(), UUID.randomUUID(), 1));
        var binding = content.candidate();
        media.accept(binding.assetId().toString(), new EventEnvelope(UUID.randomUUID(), "MediaAssetStateChanged", 1,
                binding.assetId(), 1, clock.instant(), UUID.randomUUID(), mapper.valueToTree(new MediaProjectionService.Change(
                        content.id(), binding.id(), binding.assetId(), binding.assetVersion(), MediaState.READY, 120))));
        return catalog.get(admin, content.id());
    }
    private HttpResponse<String> request(IdentityPrincipal actor, String method, String path, boolean csrf, UUID correlation) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (correlation != null) { builder.header("X-Correlation-ID", correlation.toString()); }
        List<String> cookies = new ArrayList<>();
        if (actor != null) {
            var claims = JwtClaimsSet.builder().issuer("libra-core").audience(List.of("libra-web"))
                    .subject(actor.accountId().toString()).claim("sid", actor.sessionId().toString()).claim("purpose", "access")
                    .issuedAt(clock.instant()).expiresAt(clock.instant().plusSeconds(300)).build();
            cookies.add("LIBRA_ACCESS=" + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue());
        }
        if (csrf) {
            var token = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString());
            builder.header("X-CSRF-TOKEN", mapper.readTree(token.body()).path("token").asString());
            token.headers().allValues("Set-Cookie").forEach(value -> cookies.add(value.split(";", 2)[0]));
        }
        if (!cookies.isEmpty()) { builder.header("Cookie", String.join("; ", cookies)); }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
