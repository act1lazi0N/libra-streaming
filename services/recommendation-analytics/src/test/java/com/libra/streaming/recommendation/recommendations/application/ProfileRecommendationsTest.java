package com.libra.streaming.recommendation.recommendations.application;

import com.libra.streaming.recommendation.freshness.application.ProjectionFreshness;
import com.libra.streaming.recommendation.freshness.domain.Projection;
import com.libra.streaming.recommendation.preferences.application.*;
import com.libra.streaming.recommendation.preferences.domain.InterestRules;
import com.libra.streaming.recommendation.recommendations.domain.RankedTitle;
import com.libra.streaming.recommendation.recommendations.domain.TitleCandidate;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProfileRecommendationsTest {
    private final Instant now = Instant.parse("2026-09-07T12:00:00Z");
    private final UUID account = new UUID(0, 1);
    private final UUID profile = new UUID(0, 2);
    private final ProjectionFreshness freshness = mock(ProjectionFreshness.class);
    private final CandidateStore candidates = mock(CandidateStore.class);
    private final PreferenceStore store = mock(PreferenceStore.class);
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final ProfileRecommendations recommendations = new ProfileRecommendations(candidates,
            new ProfilePreferences(store, InterestRules.DEFAULT, clock), freshness, clock);

    @Test
    void missingCheckpointDoesNotReadAnyData() {
        when(freshness.updatedAt(Projection.RECOMMENDATIONS)).thenReturn(Optional.empty());
        assertThat(recommendations.forProfile(account, profile, 20)).isEmpty();
        verifyNoInteractions(candidates, store);
    }

    @Test
    void checkpointPrecedesDataAndSnapshotCarriesItsIdentityAndTime() {
        var checkpoint = now.minusSeconds(123);
        when(freshness.updatedAt(Projection.RECOMMENDATIONS)).thenReturn(Optional.of(checkpoint));
        when(store.watched(account, profile, LocalDate.parse("2026-08-09"))).thenReturn(List.of());
        var snapshot = recommendations.forProfile(account, profile, 20).orElseThrow();
        assertThat(snapshot.profileId()).isEqualTo(profile);
        assertThat(snapshot.updatedAt()).isEqualTo(checkpoint);
        var order = inOrder(freshness, candidates, store);
        order.verify(freshness).updatedAt(Projection.RECOMMENDATIONS);
        order.verify(store).watched(account, profile, LocalDate.parse("2026-08-09"));
        order.verify(candidates).completed(account, profile);
        order.verify(candidates).hidden(account, profile);
        order.verify(candidates).viewersSince(Instant.parse("2026-08-31T12:00:00Z"));
        order.verify(candidates).titles();
        order.verifyNoMoreInteractions();
    }

    @Test
    void titlesTheProfileMarkedNotInterestedAreLeftOutAndOthersStay() {
        var kept = new TitleCandidate(new UUID(0, 10), TitleCandidate.Kind.MOVIE, List.of("Drama"), now.minusSeconds(10));
        var hidden = new TitleCandidate(new UUID(0, 11), TitleCandidate.Kind.MOVIE, List.of("Drama"), now);
        var completed = new TitleCandidate(new UUID(0, 12), TitleCandidate.Kind.MOVIE, List.of("Drama"), now);
        when(freshness.updatedAt(Projection.RECOMMENDATIONS)).thenReturn(Optional.of(now));
        when(store.watched(any(), any(), any())).thenReturn(List.of());
        when(candidates.titles()).thenReturn(List.of(kept, hidden, completed));
        when(candidates.hidden(account, profile)).thenReturn(Set.of(hidden.titleId()));
        when(candidates.completed(account, profile)).thenReturn(Set.of(completed.titleId()));
        assertThat(recommendations.forProfile(account, profile, 20).orElseThrow().titles())
                .extracting(RankedTitle::titleId).containsExactly(kept.titleId());
        // Another profile of the same account has its own mark set and still gets the title.
        var other = new UUID(0, 99);
        when(candidates.hidden(account, other)).thenReturn(Set.of());
        when(candidates.completed(account, other)).thenReturn(Set.of());
        assertThat(recommendations.forProfile(account, other, 20).orElseThrow().titles())
                .extracting(RankedTitle::titleId).containsExactlyInAnyOrder(kept.titleId(), hidden.titleId(),
                        completed.titleId());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    void rejectsLimitsOutsideTheContract(int limit) {
        assertThatIllegalArgumentException().isThrownBy(() -> recommendations.forProfile(account, profile, limit));
        verifyNoInteractions(freshness, candidates, store);
    }
}
