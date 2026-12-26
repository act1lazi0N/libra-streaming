package com.libra.streaming.recommendation.engagement.infrastructure;

import com.libra.streaming.recommendation.engagement.application.EngagementStore;
import com.libra.streaming.recommendation.ingestion.domain.EngagementChange;
import com.libra.streaming.recommendation.ingestion.domain.EventRejection;
import com.libra.streaming.recommendation.profiles.application.ProfileErasure;
import com.libra.streaming.recommendation.profiles.infrastructure.ProfileLocks;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

class JdbcEngagementStore implements EngagementStore, ProfileErasure {
    private record Stored(UUID accountId, boolean present, long version) {}

    private final JdbcTemplate jdbc;

    JdbcEngagementStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public Write record(EngagementChange change) {
        UUID profileId = change.profileId();
        // Shared profile lock: a concurrent tombstone either commits first (seen below) or erases this row after.
        ProfileLocks.shared(jdbc, profileId);
        List<Object[]> profile = jdbc.query("SELECT account_id, deleted FROM profiles WHERE profile_id = ?",
                (row, index) -> new Object[] {row.getObject("account_id", UUID.class), row.getBoolean("deleted")},
                profileId);
        if (!profile.isEmpty()) {
            // Core never moves a profile to another account.
            if (!profile.getFirst()[0].equals(change.accountId())) { throw EventRejection.conflict("PROFILE_ACCOUNT_CHANGED"); }
            if ((Boolean) profile.getFirst()[1]) { return Write.TOMBSTONED; }
        }
        long version = change.envelope().aggregateVersion();
        String list = change.type().list().name();
        int changed = jdbc.update("""
                INSERT INTO profile_title_marks AS stored (profile_id, list, content_id, account_id, present, version,
                    changed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (profile_id, list, content_id) DO UPDATE SET present = EXCLUDED.present,
                    version = EXCLUDED.version, changed_at = EXCLUDED.changed_at
                WHERE stored.version < EXCLUDED.version AND stored.account_id = EXCLUDED.account_id
                """, profileId, list, change.contentId(), change.accountId(), change.type().present(), version,
                Timestamp.from(change.envelope().occurredAt()));
        if (changed == 1) { return Write.APPLIED; }
        Stored stored = jdbc.queryForObject("""
                SELECT account_id, present, version FROM profile_title_marks
                WHERE profile_id = ? AND list = ? AND content_id = ?
                """, (row, index) -> new Stored(row.getObject("account_id", UUID.class), row.getBoolean("present"),
                        row.getLong("version")), profileId, list, change.contentId());
        if (!stored.accountId().equals(change.accountId())) { throw EventRejection.conflict("PROFILE_ACCOUNT_CHANGED"); }
        // Core gives every change of a profile its own version: the same version with another outcome is not a repeat.
        if (stored.version() == version && stored.present() != change.type().present()) {
            throw EventRejection.conflict("ENGAGEMENT_VERSION_REUSED");
        }
        return Write.STALE;
    }

    @Override
    public Set<UUID> titles(UUID accountId, UUID profileId, EngagementChange.TitleList list) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT content_id FROM profile_title_marks
                WHERE profile_id = ? AND list = ? AND account_id = ? AND present
                """, UUID.class, profileId, list.name(), accountId));
    }

    /** The lists are personal data: the tombstone removes them entirely (RA01.1, "Profiles — tombstone"). */
    @Override
    public void erase(UUID profileId) {
        jdbc.update("DELETE FROM profile_title_marks WHERE profile_id = ?", profileId);
    }
}
