package com.libra.streaming.recommendation.engagement.infrastructure;

import com.libra.streaming.recommendation.engagement.application.EngagementStore;
import com.libra.streaming.recommendation.ingestion.application.EventIntake;
import com.libra.streaming.recommendation.ingestion.domain.EngagementChange;
import com.libra.streaming.recommendation.ingestion.domain.EngagementChange.TitleList;
import com.libra.streaming.recommendation.ingestion.domain.EngagementChange.Type;
import com.libra.streaming.recommendation.ingestion.domain.EventRejection;
import com.libra.streaming.recommendation.ingestion.infrastructure.IngestionFixtures;
import com.libra.streaming.recommendation.ingestion.infrastructure.JsonCoreEventDecoder;
import com.libra.streaming.recommendation.profiles.application.ProfileProjection;
import com.libra.streaming.recommendation.profiles.application.ProfileStore;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static com.libra.streaming.recommendation.engagement.application.EngagementStore.Write.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Real PostgreSQL and the production {@code JdbcEngagementStore}: version rules, tombstones and the erasure race. */
@Testcontainers
@SpringBootTest(properties = {"libra.analytics.consumers.enabled=false",
        "libra.analytics.freshness.checkpoints.enabled=false", "libra.analytics.bootstrap.enabled=false",
        "libra.analytics.dead-letters.redrive-on-startup=false"})
@DirtiesContext
class EngagementStoreIntegrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("analytics_engagement").withUsername("analytics_engagement")
            .withPassword(UUID.randomUUID().toString());
    static final Instant AT = Instant.parse("2026-11-20T10:00:00Z");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired EngagementStore store;
    @Autowired ProfileProjection profiles;
    @Autowired EventIntake intake;

    /** A fresh account and profile per test; changes of one profile share its identity and take explicit versions. */
    private final IngestionFixtures fixtures = new IngestionFixtures();
    private final JsonCoreEventDecoder decoder = new JsonCoreEventDecoder();

    @Test
    void firstChangeIsAppliedAndStoredWithItsVersionAndPresence() {
        UUID title = UUID.randomUUID();
        var change = change(Type.WATCHLIST_ADDED, 1, title);
        assertThat(record(change)).isEqualTo(APPLIED);
        assertThat(rows(change.profileId())).containsExactly(row("WATCHLIST", title, true, 1));
        assertThat(jdbc.queryForObject("SELECT account_id FROM profile_title_marks WHERE profile_id = ?", UUID.class,
                change.profileId())).isEqualTo(change.accountId());
    }

    @Test
    void aHigherVersionReplacesAndALowerOrEqualVersionIsStale() {
        UUID title = UUID.randomUUID();
        UUID profile = change(Type.TITLE_HIDDEN, 1, title).profileId();
        assertThat(record(change(Type.TITLE_HIDDEN, 3, title))).isEqualTo(APPLIED);
        assertThat(record(change(Type.TITLE_UNHIDDEN, 5, title))).isEqualTo(APPLIED);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, false, 5));
        assertThat(record(change(Type.TITLE_HIDDEN, 4, title))).isEqualTo(STALE);
        assertThat(record(change(Type.TITLE_HIDDEN, 1, title))).isEqualTo(STALE);
        // The same version with the same outcome is a repeat (another event id for the same change), not a conflict.
        assertThat(record(change(Type.TITLE_UNHIDDEN, 5, title))).isEqualTo(STALE);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, false, 5));
        assertThat(record(change(Type.TITLE_HIDDEN, 6, title))).isEqualTo(APPLIED);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, true, 6));
    }

    @Test
    void anOldAddDeliveredAfterANewerRemoveStaysRemoved() {
        UUID title = UUID.randomUUID();
        UUID profile = change(Type.WATCHLIST_ADDED, 1, title).profileId();
        assertThat(record(change(Type.WATCHLIST_REMOVED, 2, title))).isEqualTo(APPLIED);
        assertThat(record(change(Type.WATCHLIST_ADDED, 1, title))).isEqualTo(STALE);
        assertThat(rows(profile)).containsExactly(row("WATCHLIST", title, false, 2));
        assertThat(store.titles(accountOf(profile), profile, TitleList.WATCHLIST)).isEmpty();
    }

    @Test
    void anOldRemoveDeliveredAfterANewerAddStaysAdded() {
        UUID title = UUID.randomUUID();
        UUID profile = change(Type.TITLE_HIDDEN, 1, title).profileId();
        assertThat(record(change(Type.TITLE_HIDDEN, 4, title))).isEqualTo(APPLIED);
        assertThat(record(change(Type.TITLE_UNHIDDEN, 3, title))).isEqualTo(STALE);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, true, 4));
        assertThat(store.titles(accountOf(profile), profile, TitleList.HIDDEN)).containsExactly(title);
    }

    @Test
    void watchlistAndHiddenListsOfTheSameTitleAreIndependent() {
        UUID title = UUID.randomUUID();
        UUID profile = change(Type.WATCHLIST_ADDED, 1, title).profileId();
        assertThat(record(change(Type.WATCHLIST_ADDED, 5, title))).isEqualTo(APPLIED);
        // Version 2 is lower than the watchlist row's 5, yet the HIDDEN row of the same title has none yet.
        assertThat(record(change(Type.TITLE_HIDDEN, 2, title))).isEqualTo(APPLIED);
        assertThat(record(change(Type.WATCHLIST_REMOVED, 6, title))).isEqualTo(APPLIED);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, true, 2), row("WATCHLIST", title, false, 6));
        assertThat(record(change(Type.TITLE_UNHIDDEN, 7, title))).isEqualTo(APPLIED);
        assertThat(rows(profile)).containsExactly(row("HIDDEN", title, false, 7), row("WATCHLIST", title, false, 6));
        assertThat(record(change(Type.WATCHLIST_ADDED, 8, title))).isEqualTo(APPLIED);
        assertThat(store.titles(accountOf(profile), profile, TitleList.WATCHLIST)).containsExactly(title);
        assertThat(store.titles(accountOf(profile), profile, TitleList.HIDDEN)).isEmpty();
    }

    @Test
    void theSameVersionWithTheOppositePresenceIsAConflictAndChangesNothing() {
        UUID title = UUID.randomUUID();
        UUID profile = change(Type.WATCHLIST_ADDED, 1, title).profileId();
        record(change(Type.WATCHLIST_ADDED, 4, title));
        var rejection = assertThrows(EventRejection.class, () -> record(change(Type.WATCHLIST_REMOVED, 4, title)));
        assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.EVENT_CONFLICT);
        assertThat(rejection.code()).isEqualTo("ENGAGEMENT_VERSION_REUSED");
        assertThat(rows(profile)).containsExactly(row("WATCHLIST", title, true, 4));
        // A removal at the stored version conflicts with a stored removal's opposite too.
        record(change(Type.TITLE_UNHIDDEN, 5, title));
        var other = assertThrows(EventRejection.class, () -> record(change(Type.TITLE_HIDDEN, 5, title)));
        assertThat(other.code()).isEqualTo("ENGAGEMENT_VERSION_REUSED");
    }

    @Test
    void aProfileStoredUnderAnotherAccountIsAConflict() {
        UUID title = UUID.randomUUID();
        var change = change(Type.TITLE_HIDDEN, 1, title);
        UUID otherAccount = UUID.randomUUID();
        transactionally(() -> profiles.apply(change.profileId(), otherAccount, 1, false, AT));
        var rejection = assertThrows(EventRejection.class, () -> record(change));
        assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.EVENT_CONFLICT);
        assertThat(rejection.code()).isEqualTo("PROFILE_ACCOUNT_CHANGED");
        assertThat(rows(change.profileId())).isEmpty();
    }

    @Test
    void aStoredMarkOfAnotherAccountIsAConflictEvenWhenTheProfileIsUnknown() {
        UUID title = UUID.randomUUID();
        var first = change(Type.TITLE_HIDDEN, 1, title);
        assertThat(record(first)).isEqualTo(APPLIED);
        var foreign = withAccount(change(Type.TITLE_UNHIDDEN, 2, title), UUID.randomUUID());
        var rejection = assertThrows(EventRejection.class, () -> record(foreign));
        assertThat(rejection.code()).isEqualTo("PROFILE_ACCOUNT_CHANGED");
        assertThat(rows(first.profileId())).containsExactly(row("HIDDEN", title, true, 1));
        // The same account, but a stale version of another title, is unaffected.
        assertThat(record(change(Type.TITLE_HIDDEN, 3, UUID.randomUUID()))).isEqualTo(APPLIED);
    }

    @Test
    void aTombstonedProfileIsReportedAndNothingIsWritten() {
        UUID title = UUID.randomUUID();
        var change = change(Type.TITLE_HIDDEN, 1, title);
        transactionally(() -> profiles.apply(change.profileId(), change.accountId(), 2, true, AT));
        assertThat(transactionally(() -> profiles.apply(change.profileId(), change.accountId(), 3, false, AT)))
                .isEqualTo(ProfileStore.Write.TOMBSTONED);
        assertThat(record(change)).isEqualTo(TOMBSTONED);
        assertThat(record(change(Type.WATCHLIST_ADDED, 9, title))).isEqualTo(TOMBSTONED);
        assertThat(rows(change.profileId())).isEmpty();
    }

    @Test
    void anUnknownProfileIsAppliedAndItsLaterDeletionErasesEveryRowOfThatProfileOnly() {
        UUID title = UUID.randomUUID();
        var change = change(Type.TITLE_HIDDEN, 1, title);
        var other = new IngestionFixtures().engagement(Type.TITLE_HIDDEN, 1, title);
        var otherChange = (EngagementChange) decoder.decode(other.topic(), other.key(), other.json());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles WHERE profile_id = ?", Integer.class,
                change.profileId())).isZero();
        assertThat(record(change)).isEqualTo(APPLIED);
        assertThat(record(change(Type.WATCHLIST_ADDED, 2, title))).isEqualTo(APPLIED);
        assertThat(record(change(Type.WATCHLIST_ADDED, 3, UUID.randomUUID()))).isEqualTo(APPLIED);
        assertThat(record(otherChange)).isEqualTo(APPLIED);
        assertThat(rows(change.profileId())).hasSize(3);
        assertThat(transactionally(() -> profiles.apply(change.profileId(), change.accountId(), 4, true, AT)))
                .isEqualTo(ProfileStore.Write.APPLIED);
        assertThat(rows(change.profileId())).isEmpty();
        assertThat(rows(otherChange.profileId())).hasSize(1);
    }

    @Test
    void titlesReturnsOnlyPresentRowsOfTheListAndOfThatAccount() {
        UUID hidden = UUID.randomUUID(), unhidden = UUID.randomUUID(), watched = UUID.randomUUID();
        UUID profile = change(Type.TITLE_HIDDEN, 1, hidden).profileId();
        UUID account = accountOf(profile);
        record(change(Type.TITLE_HIDDEN, 1, hidden));
        record(change(Type.TITLE_HIDDEN, 2, unhidden));
        record(change(Type.TITLE_UNHIDDEN, 3, unhidden));
        record(change(Type.WATCHLIST_ADDED, 4, watched));
        assertThat(store.titles(account, profile, TitleList.HIDDEN)).containsExactly(hidden);
        assertThat(store.titles(account, profile, TitleList.WATCHLIST)).containsExactly(watched);
        assertThat(store.titles(UUID.randomUUID(), profile, TitleList.HIDDEN)).isEmpty();
        assertThat(store.titles(account, UUID.randomUUID(), TitleList.HIDDEN)).isEmpty();
        assertThat(store.titles(account, profile, TitleList.HIDDEN)).isInstanceOf(Set.class);
    }

    @Test
    void aTombstoneCommittedAfterAnEngagementWriteErasesIt() throws Exception {
        for (int iteration = 0; iteration < 5; iteration++) { race(false); }
    }

    @Test
    void anEngagementWriteAfterACommittedTombstoneIsIgnored() throws Exception {
        for (int iteration = 0; iteration < 5; iteration++) { race(true); }
    }

    /**
     * Two transactions on one profile: the first holds its lock (the engagement write's shared one, or the tombstone's
     * exclusive one) until PostgreSQL shows the second blocked behind it; either order ends with no rows.
     */
    private void race(boolean tombstoneFirst) throws Exception {
        var fixtures = new IngestionFixtures();
        var event = fixtures.engagement(Type.TITLE_HIDDEN, 1, UUID.randomUUID());
        var change = (EngagementChange) decoder.decode(event.topic(), event.key(), event.json());
        UUID profile = change.profileId();
        var deletion = fixtures.template(com.libra.streaming.recommendation.freshness.domain.InputTopic.PROFILES,
                "profile-created");
        deletion.root().put("eventType", "ProfileDeleted").put("aggregateVersion", 2);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blockerPid = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<?> first = null;
        Future<?> second = null;
        try {
            first = pool.submit(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                if (tombstoneFirst) { profiles.apply(profile, change.accountId(), 2, true, AT); }
                else { store.record(change); }
                held.countDown();
                await(release);
            }));
            assertThat(held.await(10, TimeUnit.SECONDS)).as("first transaction holds the profile lock").isTrue();
            second = pool.submit(() -> {
                if (tombstoneFirst) { new TransactionTemplate(manager).executeWithoutResult(status -> store.record(change)); }
                else {
                    // EventIntake owns its transaction; wrapping it would test a different commit boundary.
                    assertThat(intake.accept(deletion.topic(), deletion.key(), deletion.json()))
                            .isEqualTo(EventIntake.Outcome.APPLIED);
                }
            });
            Future<?> contender = second;
            assertThrows(TimeoutException.class, () -> contender.get(200, TimeUnit.MILLISECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean waiting = false;
            while (System.nanoTime() < deadline && !waiting) {
                waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                            AND wait_event = 'advisory' AND ? = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, blockerPid.get()));
                if (!waiting) { assertThat(contender.isDone()).as("contender must still be blocked").isFalse(); }
                Thread.yield();
            }
            assertThat(waiting).as("PostgreSQL observes the advisory lock held by the first transaction").isTrue();
            release.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
            assertThat(rows(profile)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT deleted FROM profiles WHERE profile_id = ?", Boolean.class, profile)).isTrue();
        } finally {
            release.countDown();
            held.countDown();
            if (first != null) { first.cancel(true); }
            if (second != null) { second.cancel(true); }
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) { throw new AssertionError("Transaction release timed out"); }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Transaction interrupted", failure);
        }
    }

    private EngagementChange change(Type type, long version, UUID title) {
        var event = fixtures.engagement(type, version, title);
        return (EngagementChange) decoder.decode(event.topic(), event.key(), event.json());
    }

    /** The same change as sent by another account: a new object, since the decoded record is immutable. */
    private EngagementChange withAccount(EngagementChange change, UUID account) {
        return new EngagementChange(change.envelope(), change.type(), account, change.profileId(), change.contentId());
    }

    private UUID accountOf(UUID profile) { return change(Type.TITLE_HIDDEN, 1, UUID.randomUUID()).accountId(); }

    private EngagementStore.Write record(EngagementChange change) { return transactionally(() -> store.record(change)); }

    private <T> T transactionally(Supplier<T> work) { return new TransactionTemplate(manager).execute(status -> work.get()); }

    private List<String> rows(UUID profile) {
        return jdbc.queryForList("SELECT list || ':' || content_id || ':' || present || ':' || version "
                + "FROM profile_title_marks WHERE profile_id = ? ORDER BY list, content_id", String.class, profile);
    }

    private static String row(String list, UUID title, boolean present, long version) {
        return list + ":" + title + ":" + present + ":" + version;
    }
}
