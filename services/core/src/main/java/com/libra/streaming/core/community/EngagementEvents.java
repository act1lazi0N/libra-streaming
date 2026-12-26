package com.libra.streaming.core.community;

import com.libra.streaming.core.events.application.EventPort;
import com.libra.streaming.core.events.domain.CoreEventTopic;
import com.libra.streaming.core.identity.IdentityRateLimiter;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * core.engagement.v1 (RA06.1): one event per real change of a profile's watchlist or "not interested" list, written
 * in the transaction of that change. A request that changes nothing (adding a present title, removing an absent one)
 * appends nothing, so a retried request never produces a second event.
 *
 * <p>The aggregate is the profile and the version is the profile's engagement counter. Callers hold the account lock,
 * so the changes of one profile are serialized and the counter follows their commit order; a consumer keeps, per
 * profile, title and list, the change with the highest version.
 *
 * <p>Every event is permanent outbox history that one publisher drains for every topic, so real changes are budgeted
 * per account ({@link #MAX_CHANGES} per {@link #WINDOW}). Over the budget the request answers 429 RATE_LIMITED and its
 * transaction rolls back: no list change, no event, no version.
 */
@Component
public class EngagementEvents {
    /** The wire names of the four change types. */
    public enum Change {
        WATCHLIST_ADDED("WatchlistItemAdded"),
        WATCHLIST_REMOVED("WatchlistItemRemoved"),
        TITLE_HIDDEN("TitleHidden"),
        TITLE_UNHIDDEN("TitleUnhidden");

        private final String wireName;

        Change(String wireName) { this.wireName = wireName; }

        public String wireName() { return wireName; }
    }

    public static final int MAX_CHANGES = 60;
    public static final Duration WINDOW = Duration.ofMinutes(10);

    private final JdbcTemplate jdbc;
    private final EventPort events;
    private final IdentityRateLimiter limiter;

    public EngagementEvents(JdbcTemplate jdbc, EventPort events, IdentityRateLimiter limiter) {
        this.jdbc = jdbc;
        this.events = events;
        this.limiter = limiter;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Change change, UUID accountId, UUID profileId, UUID contentId, UUID correlationId) {
        Objects.requireNonNull(change, "change");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(profileId, "profileId");
        Objects.requireNonNull(contentId, "contentId");
        // Counted only for real changes: a repeated PUT or DELETE never reaches this method.
        limiter.check("engagement-change", accountId.toString(), MAX_CHANGES, WINDOW);
        Long version = jdbc.queryForObject("""
                INSERT INTO profile_engagement AS stored (profile_id, version) VALUES (?, 1)
                ON CONFLICT (profile_id) DO UPDATE SET version = stored.version + 1
                RETURNING version
                """, Long.class, profileId);
        events.append(CoreEventTopic.ENGAGEMENT, change.wireName(), profileId, Objects.requireNonNull(version),
                correlationId, Map.of("accountId", accountId, "profileId", profileId, "contentId", contentId));
    }
}
