package com.libra.streaming.recommendation.ingestion.domain;

import com.libra.streaming.recommendation.freshness.domain.InputTopic;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code core.engagement.v1} (RA06.1): one change of a profile's watchlist or "not interested" list. The aggregate is
 * the profile and its version orders every change of that profile, so the change with the highest version wins per
 * profile, title and list.
 */
public record EngagementChange(Envelope envelope, Type type, UUID accountId, UUID profileId, UUID contentId)
        implements CoreEvent {
    /** The profile list a change belongs to. */
    public enum TitleList { WATCHLIST, HIDDEN }

    public enum Type {
        WATCHLIST_ADDED("WatchlistItemAdded", TitleList.WATCHLIST, true),
        WATCHLIST_REMOVED("WatchlistItemRemoved", TitleList.WATCHLIST, false),
        TITLE_HIDDEN("TitleHidden", TitleList.HIDDEN, true),
        TITLE_UNHIDDEN("TitleUnhidden", TitleList.HIDDEN, false);

        private final String wireName;
        private final TitleList list;
        private final boolean present;

        Type(String wireName, TitleList list, boolean present) {
            this.wireName = wireName;
            this.list = list;
            this.present = present;
        }

        public String wireName() { return wireName; }

        public TitleList list() { return list; }

        /** Whether the title is on the list after this change. */
        public boolean present() { return present; }

        public static Type fromWireName(String wireName) {
            for (Type type : values()) { if (type.wireName.equals(wireName)) { return type; } }
            throw EventRejection.schema("EVENT_TYPE");
        }
    }

    public EngagementChange {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(profileId, "profileId");
        Objects.requireNonNull(contentId, "contentId");
        envelope.requireAggregate(profileId);
    }

    @Override
    public InputTopic topic() { return InputTopic.ENGAGEMENT; }
}
