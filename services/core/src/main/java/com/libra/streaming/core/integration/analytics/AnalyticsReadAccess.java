package com.libra.streaming.core.integration.analytics;

import com.libra.streaming.core.api.DomainException;
import com.libra.streaming.core.catalog.CatalogModels.Kind;
import com.libra.streaming.core.catalog.CatalogModels.PublicView;
import com.libra.streaming.core.catalog.CatalogQueries;
import com.libra.streaming.core.history.application.HistoryOperations;
import com.libra.streaming.core.identity.IdentityAccess;
import com.libra.streaming.core.identity.IdentityPrincipal;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.libra.streaming.core.integration.analytics.AnalyticsModels.*;

/** Short local transactions before/after HTTP; no account lock is held during downstream I/O. */
@Service
public class AnalyticsReadAccess {
    private final IdentityAccess access;
    private final JdbcTemplate jdbc;
    private final CatalogQueries catalog;
    private final HistoryOperations history;
    public AnalyticsReadAccess(IdentityAccess access, JdbcTemplate jdbc, CatalogQueries catalog, HistoryOperations history) {
        this.access = access; this.jdbc = jdbc; this.catalog = catalog; this.history = history;
    }
    @Transactional
    public void profile(IdentityPrincipal actor, UUID profileId) { requireProfile(actor, profileId); }
    @Transactional
    public void administrator(IdentityPrincipal actor) { access.lockCurrent(actor, true); }
    /**
     * Rechecks the live ADMIN role (revocation during the HTTP call must still deny disclosure), then names the
     * reported titles from Core's own catalog in the same transaction. Administrators see unpublished titles too:
     * the numbers describe what was watched, whatever its visibility today.
     */
    @Transactional
    public Map<UUID, TitleLabel> administratorLabels(IdentityPrincipal actor, List<UUID> contentIds) {
        access.lockCurrent(actor, true);
        if (contentIds.isEmpty()) { return Map.of(); }
        String placeholders = String.join(",", Collections.nCopies(contentIds.size(), "?"));
        Map<UUID, TitleLabel> labels = new HashMap<>();
        jdbc.query("""
                SELECT c.id, c.kind, c.published_revision IS NOT NULL AS published,
                    COALESCE(published.metadata->>'title', draft.metadata->>'title') AS title
                FROM catalog_contents c
                LEFT JOIN catalog_revisions published ON published.content_id = c.id
                    AND published.revision = c.published_revision
                LEFT JOIN catalog_revisions draft ON draft.content_id = c.id AND draft.revision = c.draft_revision
                WHERE c.id IN (%s)
                """.formatted(placeholders), row -> {
            labels.put(row.getObject("id", UUID.class), new TitleLabel(Kind.valueOf(row.getString("kind")),
                    row.getString("title"), row.getBoolean("published")));
        }, contentIds.toArray());
        return labels;
    }
    /**
     * For a SIMILAR list: the owned profile, and a seed Core shows publicly as a movie or series (404 otherwise, the
     * same answer as for a hidden title).
     */
    @Transactional
    public void profileAndSeed(IdentityPrincipal actor, UUID profileId, UUID seed) {
        requireProfile(actor, profileId);
        if (seed != null) {
            var view = catalog.get(seed);
            if (view.kind() != Kind.MOVIE && view.kind() != Kind.SERIES) { throw DomainException.missing(); }
        }
    }
    /**
     * Keeps, in Analytics' order, the titles Core can still show and recommend and the profile has not hidden (RA06.2),
     * up to {@code limit}, with the reason Analytics gave. When Analytics failed, or none of its titles is visible, the fallback is honest: Core's newest
     * titles labelled NEWLY_PUBLISHED for the lists that hold new titles, and nothing for popular and similar, for which
     * Core has no data of its own.
     */
    @Transactional
    public RecommendationList projectList(IdentityPrincipal actor, UUID profileId, ListKind list, int limit,
            Result<RecommendationListResponse> response) {
        requireProfile(actor, profileId);
        String name = list.name().toLowerCase(java.util.Locale.ROOT);
        var hidden = hiddenTitles(profileId);
        Failure reason = response.failure();
        if (reason == null) {
            var value = response.value();
            if (value.items().isEmpty() && (list == ListKind.SIMILAR || list == ListKind.POPULAR)) {
                return new RecommendationList(Source.ANALYTICS, null, name, value.algorithmVersion(), value.updatedAt(),
                        List.of());
            }
            var visible = visible(profileId, value, hidden, limit);
            if (!visible.isEmpty()) {
                return new RecommendationList(Source.ANALYTICS, null, name, value.algorithmVersion(), value.updatedAt(),
                        visible);
            }
            reason = Failure.NO_VISIBLE_CANDIDATES;
        }
        List<ListItem> fallback = list == ListKind.PERSONAL || list == ListKind.NEW
                ? newest(profileId, hidden, limit) : List.of();
        return new RecommendationList(Source.FALLBACK, reason, name, null, null, fallback);
    }
    /**
     * RA06.3: the profile's unfinished titles and discovery titles in one list, shared out by {@link BlendRules}.
     * Unfinished titles come from Core's history alone, so Analytics being down does not touch them. Discovery is
     * Analytics' PERSONAL answer or, as for that list, Core's newest titles, less every title the profile hid, can
     * resume or has finished: a title is in one group only, and one just finished does not come back as a discovery.
     */
    @Transactional
    public BlendedRecommendations projectBlend(IdentityPrincipal actor, UUID profileId, int limit,
            Result<RecommendationListResponse> response) {
        requireProfile(actor, profileId);
        var hidden = hiddenTitles(profileId);
        var resumes = new LinkedHashMap<UUID, Resume>();
        for (var title : history.unfinishedTitles(profileId)) {
            if (!hidden.contains(title.titleId())) {
                resumes.put(title.titleId(), new Resume(title.contentId(), title.title(), title.positionMs(),
                        title.durationMs(), title.updatedAt()));
            }
        }
        var unfinished = catalog.recommendedCandidates(resumes.keySet().stream().limit(limit).toList(), limit).stream()
                .map(view -> {
                    var resume = resumes.get(view.id());
                    return new BlendedItem(view, Group.CONTINUE_WATCHING, null, resume,
                            new Play(resume.contentId(), resume.title(), resume.positionMs()));
                }).toList();
        var excluded = new HashSet<>(hidden);
        excluded.addAll(resumes.keySet());
        excluded.addAll(history.finishedTitles(profileId));
        Failure reason = response.failure();
        var discovery = reason == null ? visible(profileId, response.value(), excluded, limit) : List.<ListItem>of();
        if (reason == null && discovery.isEmpty()) { reason = Failure.NO_VISIBLE_CANDIDATES; }
        if (reason != null) { discovery = newest(profileId, excluded, limit); }
        var items = BlendRules.blend(unfinished, discovery.stream()
                .map(item -> new BlendedItem(item.content(), Group.DISCOVERY, item.reason(), null, item.play()))
                .toList(), limit);
        return reason == null
                ? new BlendedRecommendations(Source.ANALYTICS, null, BlendRules.VERSION,
                        response.value().algorithmVersion(), response.value().updatedAt(), items)
                : new BlendedRecommendations(Source.FALLBACK, reason, BlendRules.VERSION, null, null, items);
    }
    /** Analytics' titles Core can show, in Analytics' order and with its reasons, less {@code excluded}. */
    private List<ListItem> visible(UUID profileId, RecommendationListResponse value, Set<UUID> excluded, int limit) {
        var reasons = new HashMap<UUID, Reason>();
        value.items().forEach(item -> reasons.put(item.contentId(), item.reason()));
        return items(profileId, catalog.recommendedCandidates(value.items().stream().map(RecommendedTitle::contentId)
                .filter(id -> !excluded.contains(id)).toList(), limit), reasons::get);
    }
    private List<ListItem> newest(UUID profileId, Set<UUID> excluded, int limit) {
        return items(profileId, catalog.newestRecommendable(limit, excluded), id -> Reason.NEWLY_PUBLISHED);
    }
    /** Every item says what to play; a title that lost its last playable item since it was selected is left out. */
    private List<ListItem> items(UUID profileId, List<PublicView> views, Function<UUID, Reason> reason) {
        var targets = history.playTargets(profileId, views.stream().map(PublicView::id).toList());
        return views.stream().filter(view -> targets.containsKey(view.id())).map(view -> {
            var target = targets.get(view.id());
            return new ListItem(view, reason.apply(view.id()),
                    new Play(target.contentId(), target.title(), target.positionMs()));
        }).toList();
    }
    @Transactional
    public Recommendations project(IdentityPrincipal actor, UUID profileId, int limit, Result<CandidateResponse> response) {
        requireProfile(actor, profileId);
        Failure reason = response.failure();
        if (reason == null) {
            var hidden = hiddenTitles(profileId);
            var items = catalog.recommendedCandidates(response.value().contentIds().stream()
                    .filter(id -> !hidden.contains(id)).toList(), limit);
            if (!items.isEmpty()) { return new Recommendations(Source.ANALYTICS, null, response.value().updatedAt(), items); }
            reason = Failure.NO_VISIBLE_CANDIDATES;
        }
        return new Recommendations(Source.FALLBACK, reason, null,
                catalog.newestRecommendable(limit, hiddenTitles(profileId)));
    }
    /**
     * The profile's "not interested" titles (RA06.2), read in the transaction that projects the answer: a hide that
     * committed before it takes effect even when Analytics has not processed the event yet.
     */
    private Set<UUID> hiddenTitles(UUID profileId) {
        return new HashSet<>(jdbc.queryForList("SELECT content_id FROM hidden_titles WHERE profile_id = ?",
                UUID.class, profileId));
    }
    private void requireProfile(IdentityPrincipal actor, UUID profileId) {
        access.lockCurrent(actor, false);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM profiles WHERE id = ? AND account_id = ?)",
                Boolean.class, profileId, actor.accountId()))) { throw DomainException.missing(); }
    }
}
