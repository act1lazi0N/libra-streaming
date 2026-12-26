package com.libra.streaming.recommendation.ingestion.infrastructure;

import com.libra.streaming.recommendation.freshness.domain.InputTopic;
import com.libra.streaming.recommendation.ingestion.domain.CatalogChange;
import com.libra.streaming.recommendation.ingestion.domain.EngagementChange;
import com.libra.streaming.recommendation.ingestion.domain.EventRejection;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Regression coverage for the shared ContractJson extraction. */
class JsonCoreEventDecoderTest {
    final JsonCoreEventDecoder decoder = new JsonCoreEventDecoder();

    @Test
    void preservesCatalogRevisionBindingAndMetadataDecoding() {
        var event = new IngestionFixtures().movie(2, "CatalogPublished");
        var decoded = (CatalogChange) decoder.decode(event.topic(), event.key(), event.json());
        assertThat(decoded.contentId().toString()).isEqualTo(event.key());
        assertThat(decoded.published().metadata().title()).isEqualTo(event.payload().path("published").path("metadata").path("title").stringValue());
        assertThat(decoded.active().contentId()).isEqualTo(decoded.contentId());
        assertThat(decoded.published().createdAt()).isEqualTo(IngestionFixtures.BASE);
    }

    @Test
    void stillRejectsUnknownNestedFieldsAndWrongScalarTypes() {
        var event = new IngestionFixtures().movie(2, "CatalogPublished");
        ((tools.jackson.databind.node.ObjectNode) event.payload().path("published").path("metadata")).put("unknown", true);
        assertThatThrownBy(() -> decoder.decode(event.topic(), event.key(), event.json())).isInstanceOf(EventRejection.class);
        var profile = new IngestionFixtures().profile(1, "ProfileCreated");
        profile.root().put("aggregateVersion", "1");
        assertThatThrownBy(() -> decoder.decode(profile.topic(), profile.key(), profile.json())).isInstanceOf(EventRejection.class);
    }

    @ParameterizedTest
    @EnumSource(EngagementChange.Type.class)
    void decodesEveryEngagementTypeToItsListAndPresence(EngagementChange.Type type) {
        var fixtures = new IngestionFixtures();
        UUID title = UUID.randomUUID();
        var event = fixtures.engagement(type, 5, title);
        var decoded = (EngagementChange) decoder.decode(event.topic(), event.key(), event.json());
        assertThat(decoded.type()).isEqualTo(type);
        assertThat(decoded.type().wireName()).isEqualTo(event.root().path("eventType").stringValue());
        assertThat(decoded.type().list()).isEqualTo(type.name().startsWith("WATCHLIST")
                ? EngagementChange.TitleList.WATCHLIST : EngagementChange.TitleList.HIDDEN);
        assertThat(decoded.type().present()).isEqualTo(type == EngagementChange.Type.WATCHLIST_ADDED
                || type == EngagementChange.Type.TITLE_HIDDEN);
        assertThat(decoded.contentId()).isEqualTo(title);
        assertThat(decoded.profileId()).isEqualTo(fixtures.profile);
        assertThat(decoded.accountId()).isEqualTo(fixtures.account);
        assertThat(decoded.envelope().aggregateVersion()).isEqualTo(5);
        assertThat(decoded.envelope().eventId()).isEqualTo(event.id());
        assertThat(decoded.topic()).isEqualTo(InputTopic.ENGAGEMENT);
    }

    @Test
    void engagementPayloadIsClosed() {
        var event = new IngestionFixtures().engagement(EngagementChange.Type.TITLE_HIDDEN, 1, UUID.randomUUID());
        event.payload().put("title", "private-canary");
        var rejection = assertThrows(EventRejection.class, () -> decoder.decode(event.topic(), event.key(), event.json()));
        assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.SCHEMA_INVALID);
        assertThat(rejection.code()).isEqualTo("ENGAGEMENT_PAYLOAD");
        assertThat(rejection.getMessage()).doesNotContain("private-canary");
    }

    @Test
    void engagementWithoutContentIdOrWithAnUnknownTypeIsSchemaInvalid() {
        var missing = new IngestionFixtures().engagement(EngagementChange.Type.TITLE_HIDDEN, 1, UUID.randomUUID());
        missing.payload().remove("contentId");
        var rejection = assertThrows(EventRejection.class, () -> decoder.decode(missing.topic(), missing.key(), missing.json()));
        assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.SCHEMA_INVALID);
        for (String type : new String[] {"TitleBanned", "ProfileCreated", "PlaybackProgressAccepted"}) {
            var unknown = new IngestionFixtures().engagement(EngagementChange.Type.TITLE_HIDDEN, 1, UUID.randomUUID());
            unknown.root().put("eventType", type);
            var unknownRejection = assertThrows(EventRejection.class,
                    () -> decoder.decode(unknown.topic(), unknown.key(), unknown.json()));
            assertThat(unknownRejection.reason()).isEqualTo(EventRejection.Reason.SCHEMA_INVALID);
            assertThat(unknownRejection.code()).isEqualTo("EVENT_TYPE");
        }
    }

    @Test
    void engagementAggregateOtherThanTheProfileIsSemanticallyInvalid() {
        var event = new IngestionFixtures().engagement(EngagementChange.Type.TITLE_HIDDEN, 1, UUID.randomUUID());
        String other = UUID.randomUUID().toString();
        event.root().put("aggregateId", other);
        var rejection = assertThrows(EventRejection.class, () -> decoder.decode(event.topic(), other, event.json()));
        assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.SEMANTIC_INVALID);
        assertThat(rejection.code()).isEqualTo("AGGREGATE_NOT_PAYLOAD_IDENTITY");
    }

    @Test
    void engagementKafkaKeyOtherThanTheAggregateIsSemanticallyInvalid() {
        var event = new IngestionFixtures().engagement(EngagementChange.Type.WATCHLIST_ADDED, 1, UUID.randomUUID());
        for (String key : new String[] {UUID.randomUUID().toString(), "not-a-uuid", null}) {
            var rejection = assertThrows(EventRejection.class, () -> decoder.decode(event.topic(), key, event.json()));
            assertThat(rejection.reason()).isEqualTo(EventRejection.Reason.SEMANTIC_INVALID);
            assertThat(rejection.code()).isEqualTo("KEY_NOT_AGGREGATE");
        }
        assertThat(decoder.decode(event.topic(), event.key(), event.json())).isNotNull();
    }

    @Test
    void stillRejectsDuplicateKeysWithoutLeakingTheBody() {
        var event = new IngestionFixtures().profile(1, "ProfileCreated");
        String body = event.json().replace("{", "{\"private-canary\":1,\"private-canary\":2,");
        assertThatThrownBy(() -> decoder.decode(InputTopic.PROFILES, event.key(), body)).isInstanceOf(EventRejection.class)
                .hasMessageNotContaining("private-canary");
    }
}
