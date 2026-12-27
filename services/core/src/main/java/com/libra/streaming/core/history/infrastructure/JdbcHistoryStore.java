package com.libra.streaming.core.history.infrastructure;

import com.libra.streaming.core.history.application.HistoryOperations.HistoryView;
import com.libra.streaming.core.history.application.HistoryOperations.UnfinishedTitle;
import com.libra.streaming.core.history.application.HistoryStore;
import com.libra.streaming.core.history.domain.PlayTargetRules;
import com.libra.streaming.core.history.domain.ResumeState;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcHistoryStore implements HistoryStore {
    private final JdbcTemplate jdbc;

    public JdbcHistoryStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public ResumeState previous(UUID profileId, UUID contentId) {
        return jdbc.query("SELECT position_ms, completed FROM watch_history WHERE profile_id = ? AND content_id = ?",
                (rs, row) -> new ResumeState(rs.getLong("position_ms"), rs.getBoolean("completed")),
                profileId, contentId).stream().findFirst().orElse(null);
    }

    @Override
    public void opened(UUID profileId, UUID contentId, UUID sessionId,
            long positionMs, long durationMs, Instant now) {
        jdbc.update("""
                INSERT INTO watch_history(profile_id, content_id, latest_session_id, position_ms, duration_ms, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (profile_id, content_id) DO UPDATE SET latest_session_id = EXCLUDED.latest_session_id,
                    position_ms = EXCLUDED.position_ms, duration_ms = EXCLUDED.duration_ms, completed = FALSE,
                    updated_at = EXCLUDED.updated_at
                """, profileId, contentId, sessionId, positionMs, durationMs, Timestamp.from(now));
    }

    @Override
    public void accepted(UUID sessionId, long positionMs, boolean completed, Instant now) {
        // Only the latest-opened session can write shared resume.
        jdbc.update("UPDATE watch_history SET position_ms = ?, completed = ?, updated_at = ? WHERE latest_session_id = ?",
                positionMs, completed, Timestamp.from(now), sessionId);
    }

    @Override
    public boolean owned(UUID accountId, UUID profileId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM profiles WHERE id = ? AND account_id = ?)",
                Boolean.class, profileId, accountId));
    }

    @Override
    public List<HistoryView> list(UUID profileId, boolean continuing, int limit, int offset) {
        // Hidden titles are absent. Current publication is used, never retained draft metadata.
        return jdbc.query("""
                SELECT h.*, r.metadata->>'title' AS title FROM watch_history h
                JOIN catalog_contents c ON c.id = h.content_id
                JOIN catalog_revisions r ON r.content_id = c.id AND r.revision = c.published_revision
                LEFT JOIN catalog_contents p ON p.id = c.parent_id
                LEFT JOIN catalog_contents g ON g.id = p.parent_id
                WHERE h.profile_id = ? AND (c.parent_id IS NULL OR p.published_revision IS NOT NULL)
                    AND (p.parent_id IS NULL OR g.published_revision IS NOT NULL)
                    AND (? = FALSE OR (h.completed = FALSE AND h.position_ms > 0))
                ORDER BY h.updated_at DESC, h.content_id LIMIT ? OFFSET ?
                """, (rs, row) -> new HistoryView(rs.getObject("content_id", UUID.class), rs.getString("title"),
                        rs.getLong("position_ms"), rs.getLong("duration_ms"), rs.getBoolean("completed"),
                        rs.getTimestamp("updated_at").toInstant()), profileId, continuing, limit, offset);
    }

    @Override
    public void clear(UUID profileId, UUID contentId) {
        if (contentId == null) {
            jdbc.update("UPDATE playback_sessions SET state = 'ENDED' WHERE profile_id = ?", profileId);
            jdbc.update("DELETE FROM watch_history WHERE profile_id = ?", profileId);
        } else {
            jdbc.update("UPDATE playback_sessions SET state = 'ENDED' WHERE profile_id = ? AND content_id = ?",
                    profileId, contentId);
            jdbc.update("DELETE FROM watch_history WHERE profile_id = ? AND content_id = ?", profileId, contentId);
        }
    }

    @Override
    public List<UnfinishedTitle> unfinishedTitles(UUID profileId) {
        // Filtered before it is grouped: an episode that cannot be resumed now gives way to the series' next latest one.
        return jdbc.query("""
                SELECT * FROM (
                    SELECT DISTINCT ON (title_id) COALESCE(series.id, item.id) AS title_id, h.content_id,
                        r.metadata->>'title' AS title, h.position_ms, h.duration_ms, h.updated_at
                    FROM watch_history h
                    JOIN catalog_contents item ON item.id = h.content_id
                    JOIN catalog_revisions r ON r.content_id = item.id AND r.revision = item.published_revision
                    JOIN catalog_media_bindings b ON b.id = item.active_binding AND b.state = 'READY'
                    LEFT JOIN catalog_contents season ON season.id = item.parent_id
                    LEFT JOIN catalog_contents series ON series.id = season.parent_id
                    WHERE h.profile_id = ? AND h.completed = FALSE AND h.position_ms > 0
                        AND (item.kind = 'MOVIE' OR (item.kind = 'EPISODE' AND season.published_revision IS NOT NULL
                            AND series.published_revision IS NOT NULL))
                    ORDER BY title_id, h.updated_at DESC, h.content_id
                ) latest
                ORDER BY updated_at DESC, title_id
                """, (rs, row) -> new UnfinishedTitle(rs.getObject("title_id", UUID.class),
                        rs.getObject("content_id", UUID.class), rs.getString("title"), rs.getLong("position_ms"),
                        rs.getLong("duration_ms"), rs.getTimestamp("updated_at").toInstant()), profileId);
    }

    @Override
    public Set<UUID> finishedTitles(UUID profileId) {
        // Analytics' completion rule (RA05.2) on Core's own history, which is ahead of any event.
        return new HashSet<>(jdbc.queryForList("""
                WITH finished AS (
                    SELECT item.id, item.kind, item.parent_id
                    FROM watch_history h JOIN catalog_contents item ON item.id = h.content_id
                    WHERE h.profile_id = ? AND h.completed
                )
                SELECT id FROM finished WHERE kind = 'MOVIE'
                UNION ALL
                SELECT series.id FROM catalog_contents series
                WHERE series.id IN (SELECT season.parent_id FROM finished
                        JOIN catalog_contents season ON season.id = finished.parent_id WHERE finished.kind = 'EPISODE')
                    AND NOT EXISTS (
                        SELECT 1 FROM catalog_contents season
                        JOIN catalog_contents episode ON episode.parent_id = season.id
                        JOIN catalog_media_bindings b ON b.id = episode.active_binding AND b.state = 'READY'
                        WHERE season.parent_id = series.id AND season.published_revision IS NOT NULL
                            AND episode.published_revision IS NOT NULL
                            AND episode.id NOT IN (SELECT id FROM finished))
                """, UUID.class, profileId));
    }

    @Override
    public Map<UUID, List<PlayTargetRules.Item>> playItems(UUID profileId, List<UUID> titleIds) {
        var items = new HashMap<UUID, List<PlayTargetRules.Item>>();
        if (titleIds.isEmpty()) { return items; }
        // An episode that cannot be played stays: when it was finished it still marks the profile's place in the series.
        jdbc.query("""
                SELECT item.title_id, item.id, r.metadata->>'title' AS title,
                    item.published AND r.content_id IS NOT NULL AND b.id IS NOT NULL AS playable,
                    COALESCE(h.completed, FALSE) AS completed, COALESCE(h.position_ms, 0) AS position_ms, h.updated_at
                FROM (
                    SELECT id AS title_id, id, published_revision, active_binding, TRUE AS published,
                        0 AS season_ordinal, 0 AS ordinal
                    FROM catalog_contents WHERE id = ANY (?) AND kind = 'MOVIE'
                    UNION ALL
                    SELECT series.id, episode.id, episode.published_revision, episode.active_binding,
                        series.published_revision IS NOT NULL AND season.published_revision IS NOT NULL,
                        season.ordinal, episode.ordinal
                    FROM catalog_contents series
                    JOIN catalog_contents season ON season.parent_id = series.id
                    JOIN catalog_contents episode ON episode.parent_id = season.id
                    WHERE series.id = ANY (?) AND series.kind = 'SERIES'
                ) item
                LEFT JOIN catalog_revisions r ON r.content_id = item.id AND r.revision = item.published_revision
                LEFT JOIN catalog_media_bindings b ON b.id = item.active_binding AND b.state = 'READY'
                LEFT JOIN watch_history h ON h.profile_id = ? AND h.content_id = item.id
                ORDER BY item.title_id, item.season_ordinal, item.ordinal
                """, statement -> {
            var ids = statement.getConnection().createArrayOf("uuid", titleIds.toArray());
            statement.setArray(1, ids);
            statement.setArray(2, ids);
            statement.setObject(3, profileId);
        }, row -> {
            var watchedAt = row.getTimestamp("updated_at");
            items.computeIfAbsent(row.getObject("title_id", UUID.class), id -> new ArrayList<>())
                    .add(new PlayTargetRules.Item(row.getObject("id", UUID.class), row.getString("title"),
                            row.getBoolean("playable"), row.getBoolean("completed"), row.getLong("position_ms"),
                            watchedAt == null ? null : watchedAt.toInstant()));
        });
        return items;
    }
}
