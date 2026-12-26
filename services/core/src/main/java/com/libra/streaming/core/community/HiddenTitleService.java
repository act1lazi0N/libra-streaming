package com.libra.streaming.core.community;

import com.libra.streaming.core.api.DomainException;
import com.libra.streaming.core.identity.IdentityAccess;
import com.libra.streaming.core.identity.IdentityPrincipal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * "Không quan tâm" per profile (RA06.2): a hidden movie or series is left out of every recommendation Core serves for
 * that profile, Analytics' answer and Core's own fallback alike, from the commit of the hide on. Undo is the removal.
 * Hiding is independent of the watchlist: neither list changes the other.
 */
@Service
public class HiddenTitleService {
    private final JdbcTemplate jdbc;
    private final IdentityAccess access;
    private final CommunityCatalog catalog;
    private final EngagementEvents events;
    private final Clock clock;

    public HiddenTitleService(JdbcTemplate jdbc, IdentityAccess access, CommunityCatalog catalog, EngagementEvents events,
            Clock clock) {
        this.jdbc = jdbc; this.access = access; this.catalog = catalog; this.events = events; this.clock = clock;
    }

    /** Only a published movie or series can be hidden; hiding it again changes nothing and emits nothing. */
    @Transactional
    public void hide(IdentityPrincipal actor, UUID profileId, UUID contentId, UUID correlationId) {
        access.lockCurrent(actor, false);
        owned(actor, profileId);
        catalog.lockPublishedTarget(contentId);
        int inserted = jdbc.update("""
                INSERT INTO hidden_titles(profile_id, content_id, hidden_at) VALUES (?, ?, ?)
                ON CONFLICT (profile_id, content_id) DO NOTHING
                """, profileId, contentId, Timestamp.from(clock.instant()));
        if (inserted == 1) {
            events.record(EngagementEvents.Change.TITLE_HIDDEN, actor.accountId(), profileId, contentId, correlationId);
        }
    }

    /** Undo works whatever the title's publication is now; undoing a title that is not hidden changes nothing. */
    @Transactional
    public void unhide(IdentityPrincipal actor, UUID profileId, UUID contentId, UUID correlationId) {
        access.lockCurrent(actor, false);
        owned(actor, profileId);
        int deleted = jdbc.update("DELETE FROM hidden_titles WHERE profile_id = ? AND content_id = ?", profileId, contentId);
        if (deleted == 1) {
            events.record(EngagementEvents.Change.TITLE_UNHIDDEN, actor.accountId(), profileId, contentId, correlationId);
        }
    }

    /** The hidden titles Core shows publicly, newest first; an unpublished one reappears here if it is published again. */
    @Transactional
    public List<Entry> list(IdentityPrincipal actor, UUID profileId, int limit, int offset) {
        access.lockCurrent(actor, false);
        owned(actor, profileId);
        CommunityCatalog.page(limit, offset);
        return jdbc.query("""
                SELECT h.content_id, h.hidden_at, c.kind, r.metadata->>'title' AS title
                FROM hidden_titles h JOIN catalog_contents c ON c.id = h.content_id
                JOIN catalog_revisions r ON r.content_id = c.id AND r.revision = c.published_revision
                WHERE h.profile_id = ? ORDER BY h.hidden_at DESC, h.content_id LIMIT ? OFFSET ?
                """, (rs, row) -> new Entry(rs.getObject("content_id", UUID.class), rs.getString("kind"),
                        rs.getString("title"), rs.getTimestamp("hidden_at").toInstant()), profileId, limit, offset);
    }

    private void owned(IdentityPrincipal actor, UUID profileId) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM profiles WHERE id = ? AND account_id = ?)",
                Boolean.class, profileId, actor.accountId()))) { throw DomainException.missing(); }
    }

    public record Entry(UUID contentId, String kind, String title, Instant hiddenAt) {}
}
