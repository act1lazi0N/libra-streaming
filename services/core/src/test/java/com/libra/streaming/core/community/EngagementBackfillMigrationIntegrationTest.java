package com.libra.streaming.core.community;

import com.libra.streaming.core.TestIdentityProperties;
import com.libra.streaming.core.identity.IdentityPrincipal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

/**
 * V10 backfill (RA06.1): the application starts on a fresh database held at version 9, watchlist entries are written
 * with plain SQL, and the migration to the latest version turns each of them into a {@code WatchlistItemAdded} event.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.flyway.target=9")
class EngagementBackfillMigrationIntegrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("engagement_backfill_test").withUsername("engagement_backfill_test").withPassword(UUID.randomUUID().toString());
    @DynamicPropertySource static void infrastructure(DynamicPropertyRegistry registry) {
        TestIdentityProperties.register(registry);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:1");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired WatchlistService watchlist;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper mapper;

    @Test void existingWatchlistEntriesBecomeVersionedEventsAndLaterChangesContinueTheSequence() {
        assertThat(jdbc.queryForObject("SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class)).isEqualTo(9);
        assertThat(jdbc.queryForObject("SELECT to_regclass('profile_engagement') IS NULL", Boolean.class)).isTrue();

        // Contents whose ids order as c1 < c2 < c3 < c4 < c5; c5 is only used after the migration.
        List<UUID> contents = new ArrayList<>();
        for (int i = 1; i <= 5; i++) { contents.add(UUID.fromString("10000000-0000-0000-0000-00000000000" + i)); }
        contents.forEach(this::publishedMovie);
        UUID first = account(); UUID second = account();
        UUID p1 = profile(first, true); UUID p2 = profile(first, false); UUID p3 = profile(second, true);
        Instant t = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.SECONDS);
        UUID c1 = contents.get(0), c2 = contents.get(1), c3 = contents.get(2), c4 = contents.get(3), c5 = contents.get(4);
        // p1: c2 is earliest, c4 next, then c1 and c3 share an added_at (content id breaks the tie).
        entry(p1, c1, t.plusSeconds(10)); entry(p1, c2, t); entry(p1, c3, t.plusSeconds(10)); entry(p1, c4, t.plusSeconds(5));
        // p2: both entries share one added_at.
        entry(p2, c3, t.plusSeconds(1)); entry(p2, c1, t.plusSeconds(1));
        // p3 has no entry at all.

        var upgrade = Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()).load();
        assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.migrate().migrationsExecuted).isZero();

        assertThat(rows(p1)).extracting(Row::version).containsExactly(1L, 2L, 3L, 4L);
        assertThat(rows(p1)).extracting(row -> row.payload().path("contentId").asString())
                .containsExactly(c2.toString(), c4.toString(), c1.toString(), c3.toString());
        assertThat(rows(p1)).extracting(Row::occurredAt)
                .containsExactly(t, t.plusSeconds(5), t.plusSeconds(10), t.plusSeconds(10));
        assertThat(rows(p2)).extracting(Row::version).containsExactly(1L, 2L);
        assertThat(rows(p2)).extracting(row -> row.payload().path("contentId").asString())
                .containsExactly(c1.toString(), c3.toString());
        assertThat(rows(p2)).extracting(Row::occurredAt).containsExactly(t.plusSeconds(1), t.plusSeconds(1));
        assertThat(rows(p3)).isEmpty();
        for (UUID profile : List.of(p1, p2)) {
            UUID account = first;
            for (Row row : rows(profile)) {
                assertThat(row.type()).isEqualTo("WatchlistItemAdded");
                assertThat(row.schemaVersion()).isEqualTo(1);
                assertThat(row.correlationId()).isNotNull();
                assertThat(row.published()).isFalse();
                assertThat(row.payload().propertyNames()).containsExactlyInAnyOrder("accountId", "profileId", "contentId");
                assertThat(row.payload().path("accountId").asString()).isEqualTo(account.toString());
                assertThat(row.payload().path("profileId").asString()).isEqualTo(profile.toString());
            }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE topic = 'core.engagement.v1'", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT event_id) FROM outbox_events WHERE topic = 'core.engagement.v1'", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT correlation_id) FROM outbox_events WHERE topic = 'core.engagement.v1'", Integer.class)).isEqualTo(6);
        assertThat(counter(p1)).isEqualTo(4L);
        assertThat(counter(p2)).isEqualTo(2L);
        assertThat(counter(p3)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_engagement", Integer.class)).isEqualTo(2);
        // The backfill does not touch the entries themselves.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watchlist_entries", Integer.class)).isEqualTo(6);

        // The sequence continues after the backfilled history.
        IdentityPrincipal owner = principal(first);
        watchlist.add(owner, p1, c5, UUID.randomUUID());
        assertThat(rows(p1)).hasSize(5);
        assertThat(rows(p1).getLast().version()).isEqualTo(5L);
        assertThat(rows(p1).getLast().payload().path("contentId").asString()).isEqualTo(c5.toString());
        watchlist.add(owner, p1, c1, UUID.randomUUID());          // already present: nothing happens
        assertThat(rows(p1)).hasSize(5);
        watchlist.remove(owner, p1, c2, UUID.randomUUID());
        assertThat(rows(p1).getLast().type()).isEqualTo("WatchlistItemRemoved");
        assertThat(rows(p1).getLast().version()).isEqualTo(6L);
        assertThat(counter(p1)).isEqualTo(6L);
        watchlist.add(principal(second), p3, c1, UUID.randomUUID());
        assertThat(rows(p3)).singleElement().satisfies(row -> assertThat(row.version()).isEqualTo(1L));
        assertThat(counter(p3)).isEqualTo(1L);
        assertThat(rows(p2)).hasSize(2);
        assertThat(counter(p2)).isEqualTo(2L);
    }

    record Row(String type, int schemaVersion, long version, Instant occurredAt, UUID correlationId, boolean published,
            tools.jackson.databind.JsonNode payload) {}

    private List<Row> rows(UUID profile) {
        return jdbc.query("""
                SELECT event_type, schema_version, aggregate_version, occurred_at, correlation_id, published_at IS NOT NULL AS published,
                    payload::text AS payload
                FROM outbox_events WHERE topic = 'core.engagement.v1' AND aggregate_id = ? ORDER BY aggregate_version
                """, (rs, n) -> new Row(rs.getString("event_type"), rs.getInt("schema_version"), rs.getLong("aggregate_version"),
                rs.getTimestamp("occurred_at").toInstant(), rs.getObject("correlation_id", UUID.class), rs.getBoolean("published"),
                mapper.readTree(rs.getString("payload"))), profile);
    }
    private Long counter(UUID profile) {
        return jdbc.queryForList("SELECT version FROM profile_engagement WHERE profile_id = ?", Long.class, profile)
                .stream().findFirst().orElse(null);
    }
    private UUID account() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_accounts(id, email, display_name, password_hash, role, email_verified) VALUES (?, ?, 'Viewer', 'inert-fixture', 'USER', true)",
                id, id + "@example.test");
        jdbc.update("INSERT INTO identity_sessions(id, account_id, created_at, expires_at) VALUES (?, ?, ?, ?)", id, id,
                Timestamp.from(Instant.now().minusSeconds(60)), Timestamp.from(Instant.now().plusSeconds(7200)));
        return id;
    }
    private IdentityPrincipal principal(UUID account) { return new IdentityPrincipal(account, account, "USER", true); }
    private UUID profile(UUID account, boolean isDefault) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles(id, account_id, name, is_default) VALUES (?, ?, 'Profile', ?)", id, account, isDefault);
        return id;
    }
    private void entry(UUID profile, UUID content, Instant addedAt) {
        jdbc.update("INSERT INTO watchlist_entries(profile_id, content_id, added_at) VALUES (?, ?, ?)", profile, content, Timestamp.from(addedAt));
    }
    /** The draft and published revisions reference each other, so the content, its revision and its publication share a transaction. */
    private void publishedMovie(UUID id) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO catalog_contents(id, kind) VALUES (?, 'MOVIE')", id);
            jdbc.update("INSERT INTO catalog_revisions(content_id, revision, metadata) VALUES (?, 1, '{\"title\":\"Title\"}'::jsonb)", id);
            jdbc.update("UPDATE catalog_contents SET published_revision = 1, published_at = now() WHERE id = ?", id);
        });
    }
}
