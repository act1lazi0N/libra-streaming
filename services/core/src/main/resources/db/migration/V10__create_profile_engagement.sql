-- RA06.1-RA06.2 (docs/analytics-watchlist-events-ra06-1.md, docs/analytics-not-interested-ra06-2.md).
-- core.engagement.v1 carries a profile's watchlist and "not interested" changes.
ALTER TABLE outbox_events DROP CONSTRAINT outbox_events_topic_check;
ALTER TABLE outbox_events ADD CONSTRAINT outbox_events_topic_check
    CHECK (topic IN ('core.catalog.v1', 'core.playback.v1', 'core.profiles.v1', 'core.engagement.v1'));

-- One counter per profile orders every engagement change of that profile: it is the aggregate version of
-- core.engagement.v1 (aggregate = profile). Every change runs under the account lock and updates this row in the
-- transaction that changes the list, so versions follow commit order and a version is never reused.
CREATE TABLE profile_engagement (
    profile_id UUID PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,
    version BIGINT NOT NULL CHECK (version > 0)
);

-- RA06.2 "Không quan tâm": titles a profile does not want recommended. Core filters recommendations with it directly,
-- whether or not Analytics has processed the event yet.
CREATE TABLE hidden_titles (
    profile_id UUID NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    content_id UUID NOT NULL REFERENCES catalog_contents(id),
    hidden_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (profile_id, content_id)
);
CREATE INDEX ix_hidden_titles_page ON hidden_titles (profile_id, hidden_at DESC, content_id);

-- Watchlist entries that predate RA06.1 become WatchlistItemAdded events at versions 1..n per profile, in the order
-- they were added. The outbox then holds the whole history, so its replay is the bootstrap of the watchlist and the
-- publisher sends the same events to the live topic.
-- SHARE MODE blocks every watchlist writer until this migration commits, and one statement numbers, emits and counts
-- from one snapshot: the events and the counters agree with each other and with the table. A Core of an earlier
-- version still running would write without events afterwards, so all old instances stop before V10 (see the doc).
LOCK TABLE watchlist_entries IN SHARE MODE;

WITH numbered AS (
    SELECT w.profile_id, w.content_id, w.added_at, p.account_id,
        row_number() OVER (PARTITION BY w.profile_id ORDER BY w.added_at, w.content_id) AS version
    FROM watchlist_entries w
    JOIN profiles p ON p.id = w.profile_id
), emitted AS (
    INSERT INTO outbox_events (event_id, topic, event_type, schema_version, aggregate_id, aggregate_version, occurred_at,
        correlation_id, payload)
    SELECT gen_random_uuid(), 'core.engagement.v1', 'WatchlistItemAdded', 1, profile_id, version,
        added_at, gen_random_uuid(),
        jsonb_build_object('accountId', account_id, 'profileId', profile_id, 'contentId', content_id)
    FROM numbered
    RETURNING aggregate_id, aggregate_version
)
INSERT INTO profile_engagement (profile_id, version)
SELECT aggregate_id, max(aggregate_version) FROM emitted GROUP BY aggregate_id;
