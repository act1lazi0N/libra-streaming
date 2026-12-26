-- RA06.1-RA06.2: core.engagement.v1, the watchlist and "not interested" changes of each profile
-- (docs/analytics-watchlist-events-ra06-1.md, docs/analytics-not-interested-ra06-2.md).
ALTER TABLE input_checkpoints DROP CONSTRAINT input_checkpoints_topic_check;
ALTER TABLE input_checkpoints ADD CONSTRAINT input_checkpoints_topic_check
    CHECK (topic IN ('core.catalog.v1', 'core.profiles.v1', 'core.playback.v1', 'core.engagement.v1'));
INSERT INTO input_checkpoints (topic) VALUES ('core.engagement.v1');

ALTER TABLE processed_events DROP CONSTRAINT processed_events_topic_check;
ALTER TABLE processed_events ADD CONSTRAINT processed_events_topic_check
    CHECK (topic IN ('core.catalog.v1', 'core.profiles.v1', 'core.playback.v1', 'core.engagement.v1'));

ALTER TABLE dead_letters DROP CONSTRAINT dead_letters_source_topic_check;
ALTER TABLE dead_letters ADD CONSTRAINT dead_letters_source_topic_check
    CHECK (source_topic IN ('core.catalog.v1', 'core.profiles.v1', 'core.playback.v1', 'core.engagement.v1'));

ALTER TABLE bootstrap_progress DROP CONSTRAINT bootstrap_progress_source_check;
ALTER TABLE bootstrap_progress ADD CONSTRAINT bootstrap_progress_source_check
    CHECK (source IN ('PROFILES', 'CATALOG', 'PLAYBACK', 'ENGAGEMENT'));

-- The latest applied change per profile, list and title. A row whose title left the list stays (present = false) so
-- that an older change delivered later cannot bring the title back; the profile's tombstone removes every row.
CREATE TABLE profile_title_marks (
    profile_id uuid NOT NULL,
    list text NOT NULL CHECK (list IN ('WATCHLIST', 'HIDDEN')),
    content_id uuid NOT NULL,
    account_id uuid NOT NULL,
    present boolean NOT NULL,
    -- The profile's engagement version of the change that set this row (Core's per-profile counter).
    version bigint NOT NULL CHECK (version > 0),
    changed_at timestamptz NOT NULL,
    PRIMARY KEY (profile_id, list, content_id)
);
