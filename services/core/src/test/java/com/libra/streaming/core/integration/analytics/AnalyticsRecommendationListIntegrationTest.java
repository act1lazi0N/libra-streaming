package com.libra.streaming.core.integration.analytics;

import com.libra.streaming.core.TestIdentityProperties;
import com.libra.streaming.core.catalog.*;
import com.libra.streaming.core.community.HiddenTitleService;
import com.libra.streaming.core.identity.*;
import com.libra.streaming.core.events.infrastructure.EventEnvelope;
import com.libra.streaming.core.playback.PlaybackModels.*;
import com.libra.streaming.core.playback.PlaybackService;
import com.libra.streaming.core.profiles.infrastructure.ProfileService;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import static com.libra.streaming.core.catalog.CatalogModels.*;
import static com.libra.streaming.core.integration.analytics.AnalyticsModels.*;
import com.sun.net.httpserver.*;
import java.util.concurrent.atomic.*;
import java.nio.charset.StandardCharsets;
import jakarta.validation.Validator;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import java.security.interfaces.RSAPublicKey;
import static org.assertj.core.api.Assertions.*;

/** Real Core HTTP/security/catalog and Testcontainers PostgreSQL; Analytics HTTP is a local stub. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AnalyticsRecommendationListIntegrationTest.TimeConfiguration.class)
class AnalyticsRecommendationListIntegrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("analytics_adapter_test").withUsername("analytics_adapter_test").withPassword(UUID.randomUUID().toString());
    @DynamicPropertySource static void infrastructure(DynamicPropertyRegistry registry) {
        TestIdentityProperties.register(registry);
        registry.add("libra.analytics.enabled", () -> true);
        registry.add("libra.analytics.base-url", () -> "http://127.0.0.1:" + DOWNSTREAM.getAddress().getPort());
        registry.add("libra.analytics.private-key", () -> AnalyticsTestKeys.privateKey(AnalyticsTestKeys.SERVICE));
        registry.add("libra.analytics.public-key", () -> AnalyticsTestKeys.publicKey(AnalyticsTestKeys.SERVICE));
        registry.add("libra.analytics.key-id", () -> "analytics-fixture");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:1");
    }
    @TestConfiguration static class TimeConfiguration {
        @Bean @Primary MutableClock analyticsClock() { return new MutableClock(); }
    }
    static final class MutableClock extends Clock {
        private Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        synchronized void reset() { now = Instant.now().truncatedTo(ChronoUnit.SECONDS); }
        synchronized void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public synchronized Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired AnalyticsReadAccess readAccess;
    @Autowired AnalyticsClient client;
    @Autowired Validator validator;
    @Autowired CatalogService catalog;
    @Autowired HiddenTitleService hidden;
    @Autowired PlaybackService playback;
    @Autowired MediaProjectionService media;
    @Autowired ProfileService profiles;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper mapper;
    @Autowired JwtEncoder encoder;
    @Autowired MutableClock clock;
    @LocalServerPort int port;
    IdentityPrincipal viewer;
    IdentityPrincipal admin;
    UUID profile;
    UUID otherProfile;
    UUID correlation;
    HttpClient http;
    @BeforeEach void setup() {
        clock.reset();
        viewer = actor(true, "USER"); admin = actor(true, "ADMIN");
        profile = profiles.list(viewer).getFirst().id();
        otherProfile = profiles.create(viewer, "Second", UUID.randomUUID()).id();
        correlation = UUID.randomUUID();
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        responder = exchange -> respond(exchange, 503, "{}");
        client.recommendations(new RecommendationQuery(viewer.accountId(), profile, 100), UUID.randomUUID());
        observed.clear();
        fixtureError.set(null);
    }
    @AfterEach void close() { http.close(); }

    interface Responder { void respond(HttpExchange exchange) throws Exception; }
    record Observed(String method, String path, String authorization, String cookie, String correlationId, String contentType, String body) {
        @Override public String toString() { return "Observed[" + method + " " + path + ", credentials redacted]"; }
    }
    static final Queue<Observed> observed = new ConcurrentLinkedQueue<>();
    static final AtomicReference<Throwable> fixtureError = new AtomicReference<>();
    static volatile Responder responder;
    static final ExecutorService downstreamThreads = Executors.newVirtualThreadPerTaskExecutor();
    static final HttpServer DOWNSTREAM = server();
    private static HttpServer server() {
        try {
            var server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(downstreamThreads);
            server.createContext("/", exchange -> {
                try (exchange) {
                    observed.add(new Observed(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Authorization"),
                            exchange.getRequestHeaders().getFirst("Cookie"), exchange.getRequestHeaders().getFirst("X-Correlation-ID"),
                            exchange.getRequestHeaders().getFirst("Content-Type"), new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                    responder.respond(exchange);
                } catch (java.io.IOException ignored) {
                    // Expected when the bounded client cancels a delayed/chunked fixture response.
                } catch (Throwable error) { fixtureError.set(error); }
            });
            server.start(); return server;
        } catch (java.io.IOException exception) { throw new IllegalStateException(exception); }
    }
    @AfterAll static void stopDownstream() { DOWNSTREAM.stop(0); downstreamThreads.shutdownNow(); }
    private static void respond(HttpExchange exchange, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
    private String path(UUID id, String list) {
        return "/v1/profiles/" + id + "/recommendations/lists/" + list;
    }

    private String query(String list, UUID seed) {
        return path(profile, list) + (list.equals("similar") ? "?contentId=" + seed : "");
    }

    private tools.jackson.databind.JsonNode result(String path) throws Exception {
        var response = request(viewer, "GET", path, null, false);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(fixtureError.get()).isNull();
        var result = mapper.readTree(response.body());
        if (path.contains("/blended")) { assertBlendShape(result); } else { assertPublicShape(result); }
        return result;
    }

    // No JSON-schema validator dependency exists in the neighbouring tests: check the closed contract key sets.
    private void assertPublicShape(tools.jackson.databind.JsonNode value) {
        assertThat(value.propertyNames()).containsExactlyInAnyOrder(
                "source", "reason", "list", "algorithmVersion", "updatedAt", "items");
        assertThat(value.path("source").asString()).isIn("ANALYTICS", "FALLBACK");
        assertThat(value.path("list").asString()).isIn("personal", "similar", "popular", "new");
        assertThat(value.path("items").isArray()).isTrue();
        assertThat(value.path("items").size()).isLessThanOrEqualTo(20);
        if (!value.path("reason").isNull()) {
            assertThat(value.path("reason").asString()).isIn("DISABLED", "UNAVAILABLE", "INVALID_RESPONSE",
                    "STALE", "NO_VISIBLE_CANDIDATES");
        }
        if (!value.path("algorithmVersion").isNull()) {
            assertThat(value.path("algorithmVersion").asString()).matches("[a-z0-9][a-z0-9.-]{0,31}");
        }
        if (!value.path("updatedAt").isNull()) { Instant.parse(value.path("updatedAt").asString()); }
        for (var item : value.path("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("content", "reason", "play");
            assertPlayShape(item);
            assertThat(item.path("reason").asString()).isIn("GENRE_INTEREST", "SIMILAR_GENRES", "POPULAR", "NEWLY_PUBLISHED");
            assertThat(item.path("content").propertyNames()).containsExactlyInAnyOrder("id", "kind", "parentId",
                    "ordinal", "revision", "metadata", "mediaReady", "durationSeconds", "publishedAt");
            UUID.fromString(item.path("content").path("id").asString());
        }
        assertNothingPrivate(value);
    }

    /** Every item says what to play: a movie names itself, a series one of its episodes. */
    private static void assertPlayShape(tools.jackson.databind.JsonNode item) {
        var play = item.path("play");
        assertThat(play.propertyNames()).containsExactlyInAnyOrder("contentId", "title", "positionMs");
        assertThat(play.path("positionMs").asLong(-1)).isGreaterThanOrEqualTo(0);
        String title = item.path("content").path("id").asString();
        if (item.path("content").path("kind").asString().equals("MOVIE")) {
            assertThat(play.path("contentId").asString()).isEqualTo(title);
            assertThat(play.path("title").asString()).isEqualTo(item.path("content").path("metadata").path("title").asString());
        } else {
            assertThat(play.path("contentId").asString()).isNotEqualTo(title);
        }
    }

    private void assertNothingPrivate(tools.jackson.databind.JsonNode value) {
        assertThat(value.toString()).doesNotContain("accountId", "profileId", "Bearer",
                viewer.accountId().toString(), admin.accountId().toString(), otherProfile.toString());
        for (var owned : profiles.list(admin)) { assertThat(value.toString()).doesNotContain(owned.id().toString()); }
    }

    private List<String> ids(tools.jackson.databind.JsonNode value) {
        var ids = new ArrayList<String>();
        value.path("items").forEach(item -> ids.add(item.path("content").path("id").asString()));
        return ids;
    }

    private Map<String, String> values(UUID seed) {
        return Map.of("accountId", viewer.accountId().toString(), "profileId", profile.toString(),
                "movieId", seed.toString(), "seriesId", UUID.randomUUID().toString(),
                "otherId", UUID.randomUUID().toString(), "updatedAt", clock.instant().minusSeconds(60).toString(),
                "staleUpdatedAt", clock.instant().minusSeconds(901).toString(),
                "futureUpdatedAt", clock.instant().plusSeconds(1).toString());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"personal", "similar", "popular", "new"})
    void sendsCanonicalV2QueryAndScopedServiceIdentity(String list) throws Exception {
        var seed = movie("Seed", Tier.FREE);
        result(query(list, seed.id()));
        assertThat(observed).hasSize(1);
        var call = observed.element();
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/internal/v2/recommendations/query");
        assertThat(call.contentType()).isEqualTo("application/json");
        assertThat(call.correlationId()).isEqualTo(correlation.toString());
        assertThat(call.cookie()).isNull();
        var fixture = AnalyticsContractFixtures.byField(AnalyticsContractFixtures.load(mapper, "analytics-v2"),
                "coreRequest", "list-" + list);
        assertThat(mapper.readTree(call.body())).isEqualTo(mapper.readTree(fixture.instantiate(values(seed.id()))));
        // Assert booleans to keep credentials out of assertion failure output.
        assertThat(call.authorization() != null && call.authorization().startsWith("Bearer ")).isTrue();
        var jwt = SignedJWT.parse(call.authorization().substring(7));
        assertThat(jwt.verify(new RSASSAVerifier((RSAPublicKey) AnalyticsTestKeys.SERVICE.getPublic()))).isTrue();
        assertThat(jwt.getJWTClaimsSet().getStringClaim("scope")).isEqualTo("recommendations:read");
        assertThat(jwt.getJWTClaimsSet().getAudience()).containsExactly(AnalyticsServiceTokens.AUDIENCE);
    }

    @Test void everyListResponseFixtureHasItsDeclaredOutcomeAfterCoreVisibility() throws Exception {
        var seed = movie("Seed", Tier.FREE);
        var fixtures = AnalyticsContractFixtures.load(mapper, "analytics-v2").stream()
                .filter(f -> f.id().startsWith("list-") && f.text("coreOutcome") != null).toList();
        assertThat(fixtures).hasSize(15);
        // All candidate placeholders are deliberately unknown to Core, including movieId. The actual seed is separate.
        var values = values(UUID.randomUUID());
        for (var fixture : fixtures) {
            String list = fixture.text("coreList");
            // Only this semantic-invalid fixture needs movieId to equal the actual seed.
            var substitutions = new HashMap<>(values);
            if (fixture.id().equals("list-similar-includes-seed")) { substitutions.put("movieId", seed.id().toString()); }
            String body = fixture.instantiate(substitutions);
            responder = exchange -> respond(exchange, 200, body);
            var actual = result(query(list, seed.id()));
            String outcome = fixture.text("coreOutcome");
            boolean emptyTruth = outcome.equals("ANALYTICS") && (list.equals("popular") || list.equals("similar"))
                    && mapper.readTree(body).path("items").isEmpty();
            assertThat(actual.path("source").asString()).as(fixture.id()).isEqualTo(emptyTruth ? "ANALYTICS" : "FALLBACK");
            assertThat(actual.path("list").asString()).as(fixture.id()).isEqualTo(list);
            if (emptyTruth) {
                assertThat(actual.path("reason").isNull()).as(fixture.id()).isTrue();
                assertThat(actual.path("algorithmVersion").asString()).isEqualTo("rules-v1");
                assertThat(Instant.parse(actual.path("updatedAt").asString())).isEqualTo(clock.instant().minusSeconds(60));
                assertThat(actual.path("items").isEmpty()).isTrue();
            } else {
                assertFallback(actual, outcome.equals("ANALYTICS") ? "NO_VISIBLE_CANDIDATES" : outcome, list);
            }
        }
    }

    @Test void unpublicationDuringHttpKeepsVisibleRankReasonsAndMetadataAndAppliesLimit() throws Exception {
        var a = movie("A", Tier.FREE);
        var b = movie("B", Tier.FREE);
        var c = movie("C", Tier.FREE);
        String body = answer(profile, ListKind.PERSONAL, List.of(
                new RecommendedTitle(b.id(), Reason.GENRE_INTEREST),
                new RecommendedTitle(UUID.randomUUID(), Reason.GENRE_INTEREST),
                new RecommendedTitle(a.id(), Reason.POPULAR), new RecommendedTitle(c.id(), Reason.NEWLY_PUBLISHED)));
        responder = exchange -> {
            // Independent Core transaction while the original request waits for Analytics.
            catalog.unpublish(admin, c.id(), new Version(c.version()), UUID.randomUUID());
            respond(exchange, 200, body);
        };
        var actual = result(path(profile, "personal"));
        assertThat(ids(actual)).containsExactly(b.id().toString(), a.id().toString());
        assertThat(actual.path("items").get(0).path("reason").asString()).isEqualTo("GENRE_INTEREST");
        assertThat(actual.path("items").get(1).path("reason").asString()).isEqualTo("POPULAR");
        assertThat(actual.path("source").asString()).isEqualTo("ANALYTICS");
        assertThat(actual.path("reason").isNull()).isTrue();
        assertThat(actual.path("algorithmVersion").asString()).isEqualTo("rules-v1");
        assertThat(Instant.parse(actual.path("updatedAt").asString())).isEqualTo(clock.instant().minusSeconds(60));
        responder = exchange -> respond(exchange, 200, body);
        assertThat(ids(result(path(profile, "personal") + "?limit=1"))).containsExactly(b.id().toString());
    }

    @Test void invalidQueriesAndNonTitleOrHiddenSeedsNeverCallAnalytics() throws Exception {
        var hidden = create(Kind.MOVIE, null, null, "Hidden", Tier.FREE);
        var unpublished = movie("Unpublished", Tier.FREE);
        catalog.unpublish(admin, unpublished.id(), new Version(unpublished.version()), UUID.randomUUID());
        var series = publish(create(Kind.SERIES, null, null, "Series", Tier.FREE));
        var season = publish(create(Kind.SEASON, series.id(), 1, "Season", Tier.FREE));
        var episode = publish(ready(create(Kind.EPISODE, season.id(), 1, "Episode", Tier.FREE)));
        for (UUID seed : List.of(hidden.id(), unpublished.id(), season.id(), episode.id(), UUID.randomUUID())) {
            assertError(query("similar", seed), 404, "NOT_FOUND");
        }
        for (String list : List.of("personal", "popular", "new")) {
            assertError(path(profile, list) + "?contentId=" + series.id(), 400, "INVALID_REQUEST");
        }
        for (String suffix : List.of("similar", "unknown", "PERSONAL", "personal?limit=0", "personal?limit=21")) {
            assertError(path(profile, suffix), 400, "INVALID_REQUEST");
        }
        assertThat(observed).isEmpty();
    }

    private void assertError(String path, int status, String code) throws Exception {
        var response = request(viewer, "GET", path, null, false);
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        assertThat(mapper.readTree(response.body()).path("code").asString()).isEqualTo(code);
        assertThat(observed).isEmpty();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"personal", "similar", "popular", "new"})
    void failuresUseHonestFallbackAndTimeoutIsBounded(String list) throws Exception {
        var seed = movie("Seed", Tier.FREE);
        var newest = movie("Newest", Tier.FREE);
        // Only these two rows change; put them after previous tests' titles, without relying on wall-clock ticks.
        jdbc.update("UPDATE catalog_contents SET published_at = (SELECT max(published_at) + interval '1 second' FROM catalog_contents) WHERE id = ?", seed.id());
        jdbc.update("UPDATE catalog_contents SET published_at = (SELECT max(published_at) + interval '1 second' FROM catalog_contents) WHERE id = ?", newest.id());
        String path = query(list, seed.id()) + (list.equals("similar") ? "&limit=2" : "?limit=2");
        for (String failure : List.of("503", "timeout", "non-json")) {
            responder = exchange -> {
                if (failure.equals("timeout")) { Thread.sleep(700); }
                respond(exchange, failure.equals("503") ? 503 : 200, failure.equals("non-json") ? "not-json" : "{}");
            };
            long start = System.nanoTime();
            var actual = result(path);
            if (failure.equals("timeout")) {
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
            }
            assertFallback(actual, failure.equals("non-json") ? "INVALID_RESPONSE" : "UNAVAILABLE", list);
            if (list.equals("personal") || list.equals("new")) {
                assertThat(ids(actual)).containsExactly(newest.id().toString(), seed.id().toString());
            }
        }
        observed.clear();
        var properties = new AnalyticsProperties(false, null, "", "", "");
        var tokens = new AnalyticsServiceTokens(properties, AnalyticsTestKeys.identity(true), AnalyticsTestKeys.playback(), clock);
        var disabled = new AnalyticsClient(properties, tokens, mapper, validator);
        try {
            // As in the report IT: real transactional access/projection, with a locally disabled adapter.
            var service = new AnalyticsReadService(readAccess, disabled, clock);
            var actual = mapper.valueToTree(service.recommendationList(viewer, profile,
                    ListKind.valueOf(list.toUpperCase(Locale.ROOT)), list.equals("similar") ? seed.id() : null, 2, correlation));
            assertPublicShape(actual);
            assertFallback(actual, "DISABLED", list);
            if (list.equals("personal") || list.equals("new")) {
                assertThat(ids(actual)).containsExactly(newest.id().toString(), seed.id().toString());
            }
            assertThat(observed).isEmpty();
        } finally { disabled.close(); }
    }

    private void assertFallback(tools.jackson.databind.JsonNode actual, String reason, String list) {
        assertThat(actual.path("source").asString()).isEqualTo("FALLBACK");
        assertThat(actual.path("reason").asString()).isEqualTo(reason);
        assertThat(actual.path("algorithmVersion").isNull()).isTrue();
        assertThat(actual.path("updatedAt").isNull()).isTrue();
        if (list.equals("popular") || list.equals("similar")) { assertThat(actual.path("items").isEmpty()).isTrue(); }
        else {
            for (var item : actual.path("items")) { assertThat(item.path("reason").asString()).isEqualTo("NEWLY_PUBLISHED"); }
        }
    }

    @Test void authenticationAndOwnershipDenyBeforeAnalyticsAndRecommendationsNeverGrantPremium() throws Exception {
        String path = path(profile, "personal");
        assertThat(request(null, "GET", path, null, false).statusCode()).isEqualTo(401);
        var stranger = actor(true, "USER");
        assertThat(request(stranger, "GET", path, null, false).statusCode()).isEqualTo(404);
        assertThat(observed).isEmpty();
        var premium = movie("Premium", Tier.PREMIUM);
        String body = answer(profile, ListKind.PERSONAL, List.of(new RecommendedTitle(premium.id(), Reason.GENRE_INTEREST)));
        responder = exchange -> respond(exchange, 200, body);
        var actual = result(path);
        assertThat(actual.path("source").asString()).isEqualTo("ANALYTICS");
        assertThat(ids(actual)).containsExactly(premium.id().toString());
        assertThat(actual.toString()).doesNotContain(stranger.accountId().toString());
        var admission = new com.libra.streaming.core.playback.PlaybackModels.Admission(profile, premium.id());
        var response = request(viewer, "POST", "/v1/playback/sessions", mapper.writeValueAsString(admission), true);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(mapper.readTree(response.body()).path("code").asString()).isEqualTo("PREMIUM_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM playback_sessions WHERE account_id = ?", Integer.class,
                viewer.accountId())).isZero();
    }

    @Test void alternatingProfilesNeverMixItemsAndEachRequestCallsAnalyticsOnce() throws Exception {
        var a = movie("First profile", Tier.FREE);
        var b = movie("Second profile", Tier.FREE);
        responder = exchange -> {
            UUID requested = UUID.fromString(mapper.readTree(observed.stream().reduce((first, last) -> last).orElseThrow().body())
                    .path("profileId").asString());
            respond(exchange, 200, answer(requested, ListKind.PERSONAL,
                    List.of(new RecommendedTitle(requested.equals(profile) ? a.id() : b.id(), Reason.GENRE_INTEREST))));
        };
        for (UUID requested : List.of(profile, otherProfile, profile, otherProfile)) {
            var actual = result(path(requested, "personal"));
            assertThat(actual.path("source").asString()).isEqualTo("ANALYTICS");
            assertThat(ids(actual)).containsExactly((requested.equals(profile) ? a : b).id().toString());
            assertThat(actual.toString()).doesNotContain(profile.toString(), otherProfile.toString());
        }
        assertThat(observed).hasSize(4);
        var requestedProfiles = new ArrayList<String>();
        for (var call : observed) { requestedProfiles.add(mapper.readTree(call.body()).path("profileId").asString()); }
        assertThat(requestedProfiles).containsExactly(profile.toString(), otherProfile.toString(), profile.toString(), otherProfile.toString());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"personal", "similar", "popular", "new"})
    void hiddenTitlesLeaveEveryListAndUnhideBringsThemBack(String list) throws Exception {
        var seed = movie("Seed", Tier.FREE);
        var a = movie("A", Tier.FREE); var b = movie("B", Tier.FREE); var c = movie("C", Tier.FREE);
        var kind = ListKind.valueOf(list.toUpperCase(Locale.ROOT));
        var reason = switch (kind) {
            case PERSONAL -> Reason.GENRE_INTEREST; case SIMILAR -> Reason.SIMILAR_GENRES;
            case POPULAR -> Reason.POPULAR; case NEW -> Reason.NEWLY_PUBLISHED;
        };
        String body = answer(profile, kind, List.of(new RecommendedTitle(a.id(), reason),
                new RecommendedTitle(b.id(), reason), new RecommendedTitle(c.id(), reason)));
        responder = exchange -> respond(exchange, 200, body);
        assertThat(ids(result(query(list, seed.id())))).containsExactly(a.id().toString(), b.id().toString(), c.id().toString());

        hidden.hide(viewer, profile, b.id(), UUID.randomUUID());
        var actual = result(query(list, seed.id()));
        assertThat(actual.path("source").asString()).isEqualTo("ANALYTICS");
        assertThat(actual.path("reason").isNull()).isTrue();
        assertThat(ids(actual)).containsExactly(a.id().toString(), c.id().toString());
        // What another profile hides has no effect here.
        hidden.hide(viewer, otherProfile, a.id(), UUID.randomUUID());
        assertThat(ids(result(query(list, seed.id())))).containsExactly(a.id().toString(), c.id().toString());
        // Unhide takes effect at once.
        hidden.unhide(viewer, profile, b.id(), UUID.randomUUID());
        assertThat(ids(result(query(list, seed.id())))).containsExactly(a.id().toString(), b.id().toString(), c.id().toString());

        // Every title Analytics named is hidden: an honest fallback without them, newest titles for the lists that hold new ones.
        for (var title : List.of(a, b, c)) { hidden.hide(viewer, profile, title.id(), UUID.randomUUID()); }
        var newest = movie("Newest", Tier.FREE);
        for (var title : List.of(a, b, c, newest)) { newerThanAll(title); }
        String limited = query(list, seed.id()) + (list.equals("similar") ? "&limit=3" : "?limit=3");
        actual = result(limited);
        assertFallback(actual, "NO_VISIBLE_CANDIDATES", list);
        assertThat(ids(actual)).doesNotContain(a.id().toString(), b.id().toString(), c.id().toString());
        if (list.equals("personal") || list.equals("new")) { assertThat(ids(actual)).first().isEqualTo(newest.id().toString()); }
        else { assertThat(ids(actual)).isEmpty(); }
        assertThat(fixtureError.get()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"personal", "similar", "popular", "new"})
    void fallbackAfterAnalyticsFailureExcludesHiddenTitles(String list) throws Exception {
        var seed = movie("Seed", Tier.FREE);
        var older = movie("Older", Tier.FREE); var newest = movie("Newest", Tier.FREE);
        newerThanAll(older); newerThanAll(newest);
        responder = exchange -> respond(exchange, 503, "{}");
        String limited = query(list, seed.id()) + (list.equals("similar") ? "&limit=1" : "?limit=1");
        var actual = result(limited);
        assertFallback(actual, "UNAVAILABLE", list);
        if (list.equals("personal") || list.equals("new")) { assertThat(ids(actual)).containsExactly(newest.id().toString()); }
        hidden.hide(viewer, profile, newest.id(), UUID.randomUUID());
        actual = result(limited);
        assertFallback(actual, "UNAVAILABLE", list);
        if (list.equals("personal") || list.equals("new")) { assertThat(ids(actual)).containsExactly(older.id().toString()); }
        // Another profile still sees it; unhide restores it for this one.
        if (list.equals("personal") || list.equals("new")) {
            assertThat(ids(result(path(otherProfile, list) + "?limit=1"))).containsExactly(newest.id().toString());
        }
        hidden.unhide(viewer, profile, newest.id(), UUID.randomUUID());
        if (list.equals("personal") || list.equals("new")) { assertThat(ids(result(limited))).containsExactly(newest.id().toString()); }
    }

    // --- RA06.3: continue watching and discovery in one list ---

    @Test void blendGivesUnfinishedTitlesAtMostThirtyPercentSpreadAmongDiscovery() throws Exception {
        var unfinished = new ArrayList<AdminView>();
        for (int i = 0; i < 5; i++) {
            unfinished.add(movie("Unfinished " + i, Tier.FREE));
            watch(unfinished.get(i).id(), 10_000 + i);
        }
        var discovery = new ArrayList<AdminView>();
        for (int i = 0; i < 9; i++) { discovery.add(movie("Discovery " + i, Tier.FREE)); }
        // Analytics does not know what is unfinished: it ranks one of those titles first and another one in the middle.
        var ranked = new ArrayList<RecommendedTitle>();
        ranked.add(new RecommendedTitle(unfinished.get(0).id(), Reason.GENRE_INTEREST));
        for (int i = 0; i < 9; i++) {
            if (i == 4) { ranked.add(new RecommendedTitle(unfinished.get(4).id(), Reason.POPULAR)); }
            ranked.add(new RecommendedTitle(discovery.get(i).id(), i < 4 ? Reason.GENRE_INTEREST : i < 7
                    ? Reason.POPULAR : Reason.NEWLY_PUBLISHED));
        }
        String body = answer(profile, ListKind.PERSONAL, ranked);
        responder = exchange -> respond(exchange, 200, body);

        var actual = blended(profile, 10);
        // Three of ten places, latest watched first, at places 0, 3 and 6; the two others are nowhere in the list.
        assertThat(ids(actual)).containsExactly(id(unfinished.get(4)), id(discovery.get(0)), id(discovery.get(1)),
                id(unfinished.get(3)), id(discovery.get(2)), id(discovery.get(3)), id(unfinished.get(2)),
                id(discovery.get(4)), id(discovery.get(5)), id(discovery.get(6)));
        assertThat(groups(actual)).containsExactly("C", "D", "D", "C", "D", "D", "C", "D", "D", "D");
        assertThat(actual.path("items").get(1).path("reason").asString()).isEqualTo("GENRE_INTEREST");
        assertThat(actual.path("items").get(7).path("reason").asString()).isEqualTo("POPULAR");
        assertThat(actual.path("source").asString()).isEqualTo("ANALYTICS");
        assertThat(actual.path("reason").isNull()).isTrue();
        assertThat(actual.path("blendVersion").asString()).isEqualTo("blend-v1");
        assertThat(actual.path("algorithmVersion").asString()).isEqualTo("rules-v1");
        var resume = actual.path("items").get(0).path("resume");
        assertThat(resume.path("contentId").asString()).isEqualTo(id(unfinished.get(4)));
        assertThat(resume.path("title").asString()).isEqualTo("Unfinished 4");
        assertThat(resume.path("positionMs").asLong()).isEqualTo(10_004);
        assertThat(resume.path("durationMs").asLong()).isEqualTo(120_000);
        assertThat(Instant.parse(resume.path("updatedAt").asString())).isEqualTo(clock.instant());
        // Discovery has nine titles left: in fourteen places all nine stay and all five unfinished titles fit.
        actual = blended(profile, 14);
        assertThat(ids(actual)).hasSize(14).doesNotHaveDuplicates().contains(id(unfinished.get(0)), id(unfinished.get(1)));
        assertThat(groups(actual)).filteredOn("C"::equals).hasSize(5);
        // The default is twelve places; the V2 query is the PERSONAL one.
        observed.clear();
        assertThat(ids(result("/v1/profiles/" + profile + "/recommendations/blended"))).hasSize(12);
        assertThat(observed).hasSize(1);
        assertThat(observed.element().path()).isEqualTo("/internal/v2/recommendations/query");
        assertThat(mapper.readTree(observed.element().body()).path("list").asString()).isEqualTo("PERSONAL");
        // Another profile of the account has watched nothing.
        responder = exchange -> respond(exchange, 200, answer(otherProfile, ListKind.PERSONAL, ranked));
        assertThat(groups(blended(otherProfile, 10))).containsOnly("D");
    }

    @Test void blendShowsASeriesOnceWithTheEpisodeToResume() throws Exception {
        var series = publish(create(Kind.SERIES, null, null, "Series", Tier.FREE));
        var season = publish(create(Kind.SEASON, series.id(), 1, "Season 1", Tier.FREE));
        var later = publish(create(Kind.SEASON, series.id(), 2, "Season 2", Tier.FREE));
        var first = publish(ready(create(Kind.EPISODE, season.id(), 1, "Episode 1", Tier.FREE)));
        var second = publish(ready(create(Kind.EPISODE, later.id(), 1, "Episode 2", Tier.FREE)));
        var opened = movie("Opened only", Tier.FREE);
        only(series, opened);
        playback.admit(viewer, new Admission(profile, opened.id()));
        watch(first.id(), 20_000);
        watch(second.id(), 30_000);
        String body = answer(profile, ListKind.PERSONAL, List.of(new RecommendedTitle(series.id(), Reason.GENRE_INTEREST),
                new RecommendedTitle(opened.id(), Reason.POPULAR)));
        responder = exchange -> respond(exchange, 200, body);
        // One entry for two unfinished episodes; a title that was only opened has nothing to resume.
        var actual = blended(profile, 12);
        assertThat(ids(actual)).containsExactly(id(series), id(opened));
        assertThat(groups(actual)).containsExactly("C", "D");
        assertThat(actual.path("items").get(0).path("content").path("kind").asString()).isEqualTo("SERIES");
        assertResume(actual, second, 30_000);
        // Hiding names the series, the history its episodes: neither comes back until the undo.
        hidden.hide(viewer, profile, series.id(), UUID.randomUUID());
        assertThat(ids(blended(profile, 12))).containsExactly(id(opened));
        hidden.unhide(viewer, profile, series.id(), UUID.randomUUID());
        assertResume(blended(profile, 12), second, 30_000);

        // Whatever stops the latest episode from being played, the series resumes at the other unfinished one.
        second = publish(whileUnpublished(second, () -> assertResume(blended(profile, 12), first, 20_000)));
        later = publish(whileUnpublished(later, () -> assertResume(blended(profile, 12), first, 20_000)));
        jdbc.update("UPDATE catalog_media_bindings SET state = 'FAILED' WHERE content_id = ?", second.id());
        assertResume(blended(profile, 12), first, 20_000);
        jdbc.update("UPDATE catalog_media_bindings SET state = 'READY' WHERE content_id = ?", second.id());
        assertResume(blended(profile, 12), second, 30_000);

        // Finishing one episode leaves the other to resume, later watched or not.
        watch(first.id(), 114_000);
        assertResume(blended(profile, 12), second, 30_000);
        // Every episode that can be played is finished: the series is not offered as a discovery either.
        later = publish(whileUnpublished(later, () -> assertThat(ids(blended(profile, 12))).containsExactly(id(opened))));
        second = publish(whileUnpublished(second, () -> assertThat(ids(blended(profile, 12))).containsExactly(id(opened))));
        jdbc.update("UPDATE catalog_media_bindings SET state = 'FAILED' WHERE content_id = ?", second.id());
        assertThat(ids(blended(profile, 12))).containsExactly(id(opened));
        jdbc.update("UPDATE catalog_media_bindings SET state = 'READY' WHERE content_id = ?", second.id());
        watch(second.id(), 120_000);
        assertThat(ids(blended(profile, 12))).containsExactly(id(opened));
        // A new episode makes it one again, with Analytics' reason.
        publish(ready(create(Kind.EPISODE, later.id(), 2, "Episode 3", Tier.FREE)));
        actual = blended(profile, 12);
        assertThat(ids(actual)).containsExactly(id(series), id(opened));
        assertThat(groups(actual)).containsExactly("D", "D");
        assertThat(actual.path("items").get(0).path("reason").asString()).isEqualTo("GENRE_INTEREST");
        // Nothing to resume while the only unfinished episode cannot be played: the new one keeps the series a discovery.
        watch(second.id(), 40_000);
        assertResume(blended(profile, 12), second, 40_000);
        jdbc.update("UPDATE catalog_media_bindings SET state = 'FAILED' WHERE content_id = ?", second.id());
        actual = blended(profile, 12);
        assertThat(ids(actual)).containsExactly(id(series), id(opened));
        assertThat(groups(actual)).containsExactly("D", "D");
    }

    private interface Check { void run() throws Exception; }

    /** Runs the check with the content unpublished; returns the view to publish it again. */
    private AdminView whileUnpublished(AdminView content, Check check) throws Exception {
        var unpublished = catalog.unpublish(admin, content.id(), new Version(content.version()), UUID.randomUUID());
        check.run();
        return unpublished;
    }

    @Test void blendStaysUsefulWhenOneGroupRunsShortAndPadsNothing() throws Exception {
        var a = movie("A", Tier.FREE); var b = movie("B", Tier.FREE); var c = movie("C", Tier.FREE);
        var d = movie("D", Tier.FREE); var unpublished = movie("Unpublished", Tier.FREE);
        only(a, b, c, d, unpublished);
        for (var title : List.of(unpublished, a, b, c)) { watch(title.id(), 60_000); }
        catalog.unpublish(admin, unpublished.id(), new Version(unpublished.version()), UUID.randomUUID());
        String one = answer(profile, ListKind.PERSONAL, List.of(new RecommendedTitle(UUID.randomUUID(), Reason.GENRE_INTEREST),
                new RecommendedTitle(d.id(), Reason.GENRE_INTEREST), new RecommendedTitle(unpublished.id(), Reason.POPULAR)));
        responder = exchange -> respond(exchange, 200, one);
        // One discovery title: continue watching passes 30% and the list is four titles long, not twelve.
        assertThat(ids(blended(profile, 12))).containsExactly(id(c), id(b), id(a), id(d));
        assertThat(ids(blended(profile, 3))).containsExactly(id(c), id(b), id(d));
        // No discovery title at all: Analytics names only an unfinished one, and Core has no other title either.
        watch(d.id(), 60_000);
        var actual = blended(profile, 12);
        assertThat(ids(actual)).containsExactly(id(d), id(c), id(b), id(a));
        assertThat(actual.path("source").asString()).isEqualTo("FALLBACK");
        assertThat(actual.path("reason").asString()).isEqualTo("NO_VISIBLE_CANDIDATES");
        // Neither group: an empty list is the truth.
        for (var title : List.of(a, b, c, d)) { hidden.hide(viewer, profile, title.id(), UUID.randomUUID()); }
        assertThat(ids(blended(profile, 12))).isEmpty();
    }

    @Test void blendKeepsContinueWatchingWhateverHappensToAnalytics() throws Exception {
        var unfinished = movie("Unfinished", Tier.FREE); var finished = movie("Finished", Tier.FREE);
        var older = movie("Older", Tier.FREE); var newest = movie("Newest", Tier.FREE);
        only(unfinished, finished, older, newest);
        for (var title : List.of(older, newest, finished, unfinished)) { newerThanAll(title); }
        watch(finished.id(), 120_000);
        watch(unfinished.id(), 45_000);
        String stale = mapper.writeValueAsString(new RecommendationListResponse(profile, ListKind.PERSONAL, "rules-v1",
                clock.instant().minusSeconds(901), List.of(new RecommendedTitle(older.id(), Reason.GENRE_INTEREST))));
        String foreign = answer(otherProfile, ListKind.PERSONAL, List.of(new RecommendedTitle(older.id(), Reason.GENRE_INTEREST)));
        var failures = new LinkedHashMap<String, Responder>();
        failures.put("UNAVAILABLE", exchange -> respond(exchange, 503, "{}"));
        failures.put("INVALID_RESPONSE", exchange -> respond(exchange, 200, foreign));
        failures.put("STALE", exchange -> respond(exchange, 200, stale));
        for (var failure : failures.entrySet()) {
            responder = failure.getValue();
            assertBlendFallback(blended(profile, 12), failure.getKey(), unfinished, newest, older);
        }
        responder = exchange -> { Thread.sleep(700); respond(exchange, 200, "{}"); };
        long start = System.nanoTime();
        assertBlendFallback(blended(profile, 12), "UNAVAILABLE", unfinished, newest, older);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
        observed.clear();
        var properties = new AnalyticsProperties(false, null, "", "", "");
        var tokens = new AnalyticsServiceTokens(properties, AnalyticsTestKeys.identity(true), AnalyticsTestKeys.playback(), clock);
        var disabled = new AnalyticsClient(properties, tokens, mapper, validator);
        try {
            assertBlendFallback(mapper.valueToTree(new AnalyticsReadService(readAccess, disabled, clock)
                    .blendedRecommendations(viewer, profile, 12, correlation)), "DISABLED", unfinished, newest, older);
            assertThat(observed).isEmpty();
        } finally { disabled.close(); }
    }

    /** The newest titles less the unfinished and the finished one; the finished one is newer than both that are listed. */
    private void assertBlendFallback(tools.jackson.databind.JsonNode actual, String reason, AdminView unfinished,
            AdminView newest, AdminView older) {
        assertBlendShape(actual);
        assertThat(actual.path("source").asString()).isEqualTo("FALLBACK");
        assertThat(actual.path("reason").asString()).isEqualTo(reason);
        assertThat(actual.path("algorithmVersion").isNull()).isTrue();
        assertThat(actual.path("updatedAt").isNull()).isTrue();
        assertThat(ids(actual)).as(reason).containsExactly(id(unfinished), id(newest), id(older));
        assertThat(groups(actual)).containsExactly("C", "D", "D");
        assertResume(actual, unfinished, 45_000);
        assertThat(actual.path("items").get(1).path("reason").asString()).isEqualTo("NEWLY_PUBLISHED");
    }

    @Test void blendAppliesHidesAndProgressMadeWhileAnalyticsAnswers() throws Exception {
        var finishing = movie("Finishing", Tier.FREE); var hiding = movie("Hiding", Tier.FREE);
        var starting = movie("Starting", Tier.FREE); var other = movie("Other", Tier.FREE);
        only(finishing, hiding, starting, other);
        var session = watch(finishing.id(), 60_000);
        watch(hiding.id(), 60_000);
        String body = answer(profile, ListKind.PERSONAL, List.of(new RecommendedTitle(finishing.id(), Reason.GENRE_INTEREST),
                new RecommendedTitle(hiding.id(), Reason.GENRE_INTEREST), new RecommendedTitle(starting.id(), Reason.GENRE_INTEREST),
                new RecommendedTitle(other.id(), Reason.POPULAR)));
        responder = exchange -> respond(exchange, 200, body);
        assertThat(ids(blended(profile, 12))).containsExactly(id(hiding), id(starting), id(finishing), id(other));
        responder = exchange -> {
            // Independent Core transactions while the original request waits for Analytics.
            playback.progress(viewer, session, new Progress(2, 119_000, 0, State.PAUSED), UUID.randomUUID());
            hidden.hide(viewer, profile, hiding.id(), UUID.randomUUID());
            watch(starting.id(), 5_000);
            respond(exchange, 200, body);
        };
        // The finished title does not come back as a discovery although Analytics still ranks it first.
        var actual = blended(profile, 12);
        assertThat(ids(actual)).containsExactly(id(starting), id(other));
        assertThat(groups(actual)).containsExactly("C", "D");
        // Hiding concerns recommendations only: the title stays in the profile's own continue watching, and undo restores it.
        var continuing = mapper.readTree(request(viewer, "GET", "/v1/profiles/" + profile + "/continue-watching", null, false).body());
        assertThat(continuing.findValuesAsString("contentId")).containsExactly(id(starting), id(hiding));
        hidden.unhide(viewer, profile, hiding.id(), UUID.randomUUID());
        responder = exchange -> respond(exchange, 200, body);
        assertThat(ids(blended(profile, 12))).containsExactly(id(starting), id(hiding), id(other));
    }

    @Test void blendDeniesInvalidOrForeignRequestsBeforeAnalytics() throws Exception {
        String path = "/v1/profiles/" + profile + "/recommendations/blended";
        for (String query : List.of("?limit=0", "?limit=21", "?limit=x")) { assertError(path + query, 400, "INVALID_REQUEST"); }
        assertThat(request(null, "GET", path, null, false).statusCode()).isEqualTo(401);
        assertThat(request(actor(true, "USER"), "GET", path, null, false).statusCode()).isEqualTo(404);
        assertThat(observed).isEmpty();
        // The profile is checked again after the call.
        responder = exchange -> {
            jdbc.update("DELETE FROM profiles WHERE id = ?", otherProfile);
            respond(exchange, 200, answer(otherProfile, ListKind.PERSONAL, List.of()));
        };
        assertThat(request(viewer, "GET", "/v1/profiles/" + otherProfile + "/recommendations/blended", null, false)
                .statusCode()).isEqualTo(404);
        assertThat(observed).hasSize(1);
    }

    // --- RA06.4: what a card's play action opens ---

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"personal", "similar", "popular", "new"})
    void everyListNamesTheEpisodeToPlayAndFollowsTheProfilesHistory(String list) throws Exception {
        var seed = movie("Seed", Tier.FREE);
        var movie = movie("Movie", Tier.FREE);
        var series = publish(create(Kind.SERIES, null, null, "Series", Tier.FREE));
        // Created against viewing order: season 2 first, and in season 1 episode 2 before episode 1.
        var second = publish(create(Kind.SEASON, series.id(), 2, "Season 2", Tier.FREE));
        var third = publish(ready(create(Kind.EPISODE, second.id(), 1, "S2E1", Tier.PREMIUM)));
        var first = publish(create(Kind.SEASON, series.id(), 1, "Season 1", Tier.FREE));
        var two = publish(ready(create(Kind.EPISODE, first.id(), 2, "S1E2", Tier.FREE)));
        var one = publish(ready(create(Kind.EPISODE, first.id(), 1, "S1E1", Tier.FREE)));
        var broken = publish(ready(create(Kind.EPISODE, first.id(), 3, "S1E3 with failed media", Tier.FREE)));
        jdbc.update("UPDATE catalog_media_bindings SET state = 'FAILED' WHERE content_id = ?", broken.id());
        ready(create(Kind.EPISODE, first.id(), 4, "S1E4 draft", Tier.FREE));
        var kind = ListKind.valueOf(list.toUpperCase(Locale.ROOT));
        var reason = switch (kind) {
            case PERSONAL -> Reason.GENRE_INTEREST; case SIMILAR -> Reason.SIMILAR_GENRES;
            case POPULAR -> Reason.POPULAR; case NEW -> Reason.NEWLY_PUBLISHED;
        };
        String body = answer(profile, kind, List.of(new RecommendedTitle(series.id(), reason),
                new RecommendedTitle(movie.id(), reason)));
        responder = exchange -> respond(exchange, 200, body);

        assertPlays(result(query(list, seed.id())), one, "S1E1", 0, movie, 0);
        // Unfinished titles stay in these lists: their card opens where the profile stopped.
        watch(two.id(), 30_000);
        watch(movie.id(), 45_000);
        assertPlays(result(query(list, seed.id())), two, "S1E2", 30_000, movie, 45_000);
        // Finished: on to the next season, whose episode is Premium. The list names it, admission refuses it.
        watch(two.id(), 120_000);
        watch(movie.id(), 120_000);
        assertPlays(result(query(list, seed.id())), third, "S2E1", 0, movie, 0);
        var refused = request(viewer, "POST", "/v1/playback/sessions",
                mapper.writeValueAsString(new Admission(profile, third.id())), true);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(mapper.readTree(refused.body()).path("code").asString()).isEqualTo("PREMIUM_REQUIRED");
        // The finished episode marks the place even when it is no longer published.
        whileUnpublished(two, () -> assertPlays(result(query(list, seed.id())), third, "S2E1", 0, movie, 0));
        // Another profile, which watched nothing, starts at the first one.
        responder = exchange -> respond(exchange, 200, answer(otherProfile, kind, List.of(
                new RecommendedTitle(series.id(), reason), new RecommendedTitle(movie.id(), reason))));
        assertPlays(result(path(otherProfile, list) + (list.equals("similar") ? "?contentId=" + seed.id() : "")),
                one, "S1E1", 0, movie, 0);
        // The next episode disappears, then its season: back to the one never watched.
        responder = exchange -> respond(exchange, 200, body);
        publish(whileUnpublished(third, () -> assertPlays(result(query(list, seed.id())), one, "S1E1", 0, movie, 0)));
        assertPlays(result(query(list, seed.id())), third, "S2E1", 0, movie, 0);
        whileUnpublished(second, () -> assertPlays(result(query(list, seed.id())), one, "S1E1", 0, movie, 0));
    }

    @Test void blendAndItsFallbackNameTheEpisodeAfterTheOneFinished() throws Exception {
        var series = publish(create(Kind.SERIES, null, null, "Series", Tier.FREE));
        var season = publish(create(Kind.SEASON, series.id(), 1, "Season", Tier.FREE));
        var one = publish(ready(create(Kind.EPISODE, season.id(), 1, "Episode 1", Tier.FREE)));
        var two = publish(ready(create(Kind.EPISODE, season.id(), 2, "Episode 2", Tier.FREE)));
        var movie = movie("Movie", Tier.FREE);
        only(series, movie);
        String body = answer(profile, ListKind.PERSONAL, List.of(new RecommendedTitle(series.id(), Reason.GENRE_INTEREST),
                new RecommendedTitle(movie.id(), Reason.POPULAR)));
        responder = exchange -> respond(exchange, 200, body);
        assertPlays(blended(profile, 12), one, "Episode 1", 0, movie, 0);
        // While the episode is unfinished the series is in continue watching and plays its resume point.
        watch(one.id(), 20_000);
        var actual = blended(profile, 12);
        assertThat(groups(actual)).containsExactly("C", "D");
        assertPlays(actual, one, "Episode 1", 20_000, movie, 0);
        // Finished, the series is a discovery again and goes on with the next episode; opening it changes nothing.
        watch(one.id(), 120_000);
        playback.admit(viewer, new Admission(profile, two.id()));
        actual = blended(profile, 12);
        assertThat(groups(actual)).containsExactly("D", "D");
        assertPlays(actual, two, "Episode 2", 0, movie, 0);
        // Core's own fallback chooses the same way.
        newerThanAll(movie); newerThanAll(series);
        responder = exchange -> respond(exchange, 503, "{}");
        actual = blended(profile, 12);
        assertThat(actual.path("source").asString()).isEqualTo("FALLBACK");
        assertPlays(actual, two, "Episode 2", 0, movie, 0);
        assertPlays(result(path(profile, "new")), two, "Episode 2", 0, movie, 0);
    }

    /** The first item is the series with this target, the second the movie. */
    private static void assertPlays(tools.jackson.databind.JsonNode value, AdminView episode, String title, long positionMs,
            AdminView movie, long moviePositionMs) {
        assertThat(value.path("items")).hasSize(2);
        var play = value.path("items").get(0).path("play");
        assertThat(play.path("contentId").asString()).as(title).isEqualTo(id(episode));
        assertThat(play.path("title").asString()).isEqualTo(title);
        assertThat(play.path("positionMs").asLong()).isEqualTo(positionMs);
        play = value.path("items").get(1).path("play");
        assertThat(play.path("contentId").asString()).isEqualTo(id(movie));
        assertThat(play.path("positionMs").asLong()).isEqualTo(moviePositionMs);
    }

    private tools.jackson.databind.JsonNode blended(UUID id, int limit) throws Exception {
        return result("/v1/profiles/" + id + "/recommendations/blended?limit=" + limit);
    }

    private static String id(AdminView title) { return title.id().toString(); }

    private static List<String> groups(tools.jackson.databind.JsonNode value) {
        var groups = new ArrayList<String>();
        value.path("items").forEach(item -> groups.add(item.path("group").asString().substring(0, 1)));
        return groups;
    }

    private static void assertResume(tools.jackson.databind.JsonNode value, AdminView playable, long positionMs) {
        var item = value.path("items").get(0);
        assertThat(item.path("group").asString()).isEqualTo("CONTINUE_WATCHING");
        assertThat(item.path("resume").path("contentId").asString()).isEqualTo(id(playable));
        assertThat(item.path("resume").path("positionMs").asLong()).isEqualTo(positionMs);
    }

    /** The profile's own real history: an admission and one accepted report, a second after the previous one. */
    private UUID watch(UUID contentId, long positionMs) {
        clock.advance(1);
        UUID session = playback.admit(viewer, new Admission(profile, contentId)).view().sessionId();
        playback.progress(viewer, session, new Progress(1, positionMs, 0, State.PAUSED), UUID.randomUUID());
        return session;
    }

    /** Leaves the profile a catalog of its own: every title of the other tests is hidden from it. */
    private void only(AdminView... titles) {
        var kept = Arrays.stream(titles).map(AdminView::id).toList();
        for (UUID other : jdbc.queryForList("SELECT id FROM catalog_contents WHERE kind IN ('MOVIE', 'SERIES')", UUID.class)) {
            if (!kept.contains(other)) {
                jdbc.update("INSERT INTO hidden_titles(profile_id, content_id, hidden_at) VALUES (?, ?, now())", profile, other);
            }
        }
    }

    private void assertBlendShape(tools.jackson.databind.JsonNode value) {
        assertThat(value.propertyNames()).containsExactlyInAnyOrder(
                "source", "reason", "blendVersion", "algorithmVersion", "updatedAt", "items");
        for (var item : value.path("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("content", "group", "reason", "resume", "play");
            assertPlayShape(item);
            assertThat(item.path("content").path("kind").asString()).isIn("MOVIE", "SERIES");
            boolean unfinished = item.path("group").asString().equals("CONTINUE_WATCHING");
            if (!unfinished) { assertThat(item.path("group").asString()).isEqualTo("DISCOVERY"); }
            assertThat(item.path("reason").isNull()).isEqualTo(unfinished);
            assertThat(item.path("resume").isNull()).isNotEqualTo(unfinished);
            if (unfinished) {
                assertThat(item.path("resume").propertyNames()).containsExactlyInAnyOrder(
                        "contentId", "title", "positionMs", "durationMs", "updatedAt");
                for (String field : List.of("contentId", "title", "positionMs")) {
                    assertThat(item.path("play").path(field)).isEqualTo(item.path("resume").path(field));
                }
            } else {
                assertThat(item.path("reason").asString()).isIn("GENRE_INTEREST", "POPULAR", "NEWLY_PUBLISHED");
            }
        }
        assertNothingPrivate(value);
    }

    /** Makes the title the newest published one, without relying on wall-clock ticks. */
    private void newerThanAll(AdminView title) {
        jdbc.update("UPDATE catalog_contents SET published_at = (SELECT max(published_at) + interval '1 second' FROM catalog_contents) WHERE id = ?", title.id());
    }

    private String answer(UUID profileId, ListKind list, List<RecommendedTitle> items) {
        return mapper.writeValueAsString(new RecommendationListResponse(profileId, list, "rules-v1",
                clock.instant().minusSeconds(60), items));
    }

    private AdminView adminCall(String suffix, Object body, int expected) throws Exception {
        var response = request(admin, "POST", "/v1/admin/catalog" + suffix, mapper.writeValueAsString(body), true);
        assertThat(response.statusCode()).isEqualTo(expected);
        return mapper.readValue(response.body(), AdminView.class);
    }

    private AdminView create(Kind kind, UUID parent, Integer ordinal, String title, Tier tier) throws Exception {
        return adminCall("", new Create(kind, parent, ordinal,
                new Metadata(title, "Description", List.of("drama"), 2026, "en", List.of(), List.of(), tier)), 201);
    }

    private AdminView movie(String title, Tier tier) throws Exception { return publish(ready(create(Kind.MOVIE, null, null, title, tier))); }
    private AdminView publish(AdminView content) throws Exception {
        return adminCall("/" + content.id() + "/publication", new Version(content.version()), 200);
    }
    private AdminView ready(AdminView content) throws Exception {
        content = adminCall("/" + content.id() + "/media-bindings", new Bind(content.version(), UUID.randomUUID(), 1), 200);
        var binding = content.candidate();
        media.accept(binding.assetId().toString(), new EventEnvelope(UUID.randomUUID(), "MediaAssetStateChanged", 1,
                binding.assetId(), 1, clock.instant(), UUID.randomUUID(), mapper.valueToTree(new MediaProjectionService.Change(
                        content.id(), binding.id(), binding.assetId(), binding.assetVersion(), MediaState.READY, 120))));
        return catalog.get(admin, content.id());
    }

    private IdentityPrincipal actor(boolean verified, String role) {
        UUID id = UUID.randomUUID(); UUID sid = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_accounts(id, email, display_name, password_hash, role, email_verified) VALUES (?, ?, 'Viewer', 'inert-fixture', ?, ?)",
                id, id + "@example.test", role, verified);
        new TransactionTemplate(transactions).executeWithoutResult(status -> profiles.initialize(id, "Viewer"));
        jdbc.update("INSERT INTO identity_sessions(id, account_id, created_at, expires_at) VALUES (?, ?, ?, ?)", sid,
                id, Timestamp.from(clock.instant().minusSeconds(60)), Timestamp.from(clock.instant().plusSeconds(3600)));
        return new IdentityPrincipal(id, sid, role, verified);
    }
    private HttpResponse<String> request(IdentityPrincipal actor, String method, String path, String body, boolean csrf) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(20)).header("X-Correlation-ID", correlation.toString())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        List<String> cookies = new ArrayList<>();
        if (actor != null) {
            var claims = JwtClaimsSet.builder().issuer("libra-core").audience(List.of("libra-web"))
                    .subject(actor.accountId().toString()).claim("sid", actor.sessionId().toString()).claim("purpose", "access")
                    .issuedAt(clock.instant()).expiresAt(clock.instant().plusSeconds(300)).build();
            cookies.add("LIBRA_ACCESS=" + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue());
        }
        if (csrf) {
            var token = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString());
            builder.header("X-CSRF-TOKEN", mapper.readTree(token.body()).path("token").asString());
            token.headers().allValues("Set-Cookie").forEach(value -> cookies.add(value.split(";", 2)[0]));
        }
        if (!cookies.isEmpty()) { builder.header("Cookie", String.join("; ", cookies)); }
        if (body != null) { builder.header("Content-Type", "application/json"); }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
