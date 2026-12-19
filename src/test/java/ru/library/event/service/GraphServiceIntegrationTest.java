package ru.library.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.tinkerpop.gremlin.structure.T;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.library.event.config.GraphAccessGuard;
import ru.library.event.config.JanusGraphProvider;
import ru.library.event.config.JanusGraphSchemaInitializer;
import ru.library.event.couch.CouchDbClient;
import ru.library.event.model.Event;
import ru.library.event.model.UserAccount;
import ru.library.event.model.UserRole;
import ru.library.event.repository.CouchDbEventRepository;
import ru.library.event.repository.UserAccountRepository;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphServiceIntegrationTest {

    private JanusGraph graph;
    private JanusGraphProvider provider;
    private GraphAccessGuard guard;
    private UserAccountRepository userRepository;
    private FakeEventRepository eventRepository;
    private FakeCouchDbClient couch;
    private GraphProjectionService projectionService;
    private GraphQueryService queryService;

    private UserAccount admin;
    private UserAccount reader;
    private Event event1;
    private Event event2;
    private ObjectNode createAction1;
    private ObjectNode createAction2;
    private List<UserAccount> users;
    private List<Event> events;
    private List<JsonNode> actions;

    @BeforeEach
    void setUp() {
        graph = JanusGraphFactory.build()
                .set("storage.backend", "inmemory")
                .open();
        new JanusGraphSchemaInitializer().initializeSchema(graph);

        provider = new TestGraphProvider(graph);
        guard = new GraphAccessGuard();

        admin = new UserAccount("admin", "hash", "Administrator");
        admin.setRole(UserRole.ADMIN);
        admin.setCreatedAt(LocalDateTime.of(2026, 1, 1, 12, 0));

        reader = new UserAccount("reader", "hash", "Reader");
        reader.setRole(UserRole.USER);
        reader.setCreatedAt(LocalDateTime.of(2026, 1, 2, 12, 0));

        event1 = new Event("Book One", "Description", "Author One", "Category", 3);
        event1.setId("event-1");
        event1.setCreatedAt(LocalDateTime.of(2026, 1, 3, 12, 0));

        event2 = new Event("Book Two", "Description", "Author Two", "Category", 1);
        event2.setId("event-2");
        event2.setCreatedAt(LocalDateTime.of(2026, 1, 4, 12, 0));

        ObjectMapper mapper = new ObjectMapper();
        createAction1 = mapper.createObjectNode();
        createAction1.put("_id", "action-1");
        createAction1.put("type", "action");
        createAction1.put("action", "CREATE");
        createAction1.put("userId", "admin");
        createAction1.put("eventId", "event-1");

        createAction2 = mapper.createObjectNode();
        createAction2.put("_id", "action-2");
        createAction2.put("type", "action");
        createAction2.put("action", "CREATE");
        createAction2.put("userId", "admin");
        createAction2.put("eventId", "event-2");

        users = List.of(admin, reader);
        events = List.of(event1, event2);
        actions = List.of(createAction1, createAction2);

        userRepository = (UserAccountRepository) Proxy.newProxyInstance(
                UserAccountRepository.class.getClassLoader(),
                new Class<?>[]{UserAccountRepository.class},
                (proxy, method, methodArgs) -> {
                    if ("findAll".equals(method.getName()) && (methodArgs == null || methodArgs.length == 0)) {
                        return users;
                    }
                    if ("toString".equals(method.getName())) {
                        return "FakeUserAccountRepository";
                    }
                    throw new UnsupportedOperationException("Unexpected repository call: " + method.getName());
                }
        );

        eventRepository = new FakeEventRepository(couch = new FakeCouchDbClient(), () -> events);
        couch.setDocuments(() -> actions);

        projectionService = new GraphProjectionService(
                provider,
                guard,
                userRepository,
                eventRepository,
                couch
        );
        queryService = new GraphQueryService(provider, guard, 100);
    }

    @AfterEach
    void tearDown() {
        if (graph != null && graph.isOpen()) {
            graph.close();
        }
    }

    @Test
    void synchronizeBuildsProjectionAndReconcileReportsConsistentGraph() {
        Map<String, Object> result = projectionService.synchronize();

        assertEquals("synchronized", result.get("status"));
        assertEquals("incremental-upsert", result.get("syncMode"));
        assertEquals(13L, result.get("vertices"));
        assertEquals(12L, result.get("edges"));
        assertEquals(13, result.get("createdVertices"));
        assertEquals(12, result.get("createdEdges"));
        assertEquals(2, result.get("createdEventRelations"));

        Map<String, Object> reconcile = projectionService.reconcile();
        assertEquals("consistent", reconcile.get("status"));
        assertEquals(true, reconcile.get("consistent"));
        assertEquals(13, reconcile.get("expectedVertices"));
        assertEquals(13, reconcile.get("actualVertices"));
        assertEquals(12, reconcile.get("expectedEdges"));
        assertEquals(12, reconcile.get("actualEdges"));
    }

    @Test
    void synchronizeUpdatesExistingVerticesAndDeletesOrphans() {
        projectionService.synchronize();

        event1.setTitle("Book One Updated");
        Map<String, Object> updateResult = projectionService.synchronize();

        assertEquals(1, updateResult.get("updatedVertices"));
        assertEquals(0, updateResult.get("createdVertices"));
        assertEquals(0, updateResult.get("deletedVertices"));
        assertEquals(true, projectionService.reconcile().get("consistent"));

        events = List.of(event1);
        Map<String, Object> deleteResult = projectionService.synchronize();

        assertEquals(1, deleteResult.get("deletedVertices"));
        assertEquals(12L, deleteResult.get("vertices"));
        assertEquals(11L, deleteResult.get("edges"));
        assertEquals(true, projectionService.reconcile().get("consistent"));
    }

    @Test
    void inheritedPermissionsUseRoleChainInSingleTraversal() {
        projectionService.synchronize();

        List<String> adminPermissions = queryService.effectivePermissions("admin");
        assertEquals(
                List.of(
                        "EVENT_CREATE",
                        "EVENT_DELETE",
                        "EVENT_READ",
                        "EVENT_UPDATE",
                        "ROLE_MANAGE",
                        "USER_MANAGE"
                ),
                adminPermissions
        );
        assertEquals(List.of("EVENT_READ"), queryService.effectivePermissions("reader"));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> queryService.effectivePermissions("missing")
        );
        assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
    }

    @Test
    void neighborsSupportDepthAndDirection() {
        projectionService.synchronize();

        List<GraphQueryService.NeighborResponse> outNeighbors =
                queryService.neighbors("user:admin", 1, "out");
        assertTrue(outNeighbors.stream().anyMatch(n -> n.stableId().equals("role:ADMIN")));
        assertTrue(outNeighbors.stream().anyMatch(n -> n.stableId().equals("event:event-1")));

        List<GraphQueryService.NeighborResponse> inNeighbors =
                queryService.neighbors("event:event-1", 1, "in");
        assertTrue(inNeighbors.stream().anyMatch(n -> n.stableId().equals("user:admin")));

        List<GraphQueryService.NeighborResponse> depthTwo =
                queryService.neighbors("user:admin", 2, "both");
        assertTrue(depthTwo.stream().anyMatch(n ->
                n.stableId().equals("role:LIBRARIAN") && n.depth() == 2));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> queryService.neighbors("user:admin", 1, "sideways")
        );
        assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
    }

    @Test
    void profileReturnsStructuredStepsForConnectedAndIsolatedVertices() {
        projectionService.synchronize();

        Map<String, Object> profile = queryService.profile("user:admin");
        assertTrue(profile.containsKey("durationMs"));
        assertNotNull(profile.get("metrics"));
        assertTrue(((List<?>) profile.get("steps")).size() > 0);

        graph.traversal().V().drop().iterate();
        graph.addVertex(T.label, "User", "stableId", "user:isolated");
        graph.tx().commit();

        Map<String, Object> isolated = queryService.profile("user:isolated");
        assertTrue(((List<?>) isolated.get("steps")).size() > 0);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> queryService.profile("user:missing")
        );
        assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
    }

    @Test
    void connectedComponentsAndMaxVertexLimit() {
        projectionService.synchronize();

        List<GraphQueryService.ComponentResponse> components =
                queryService.connectedComponents();
        assertFalse(components.isEmpty());
        int total = components.stream().mapToInt(GraphQueryService.ComponentResponse::size).sum();
        assertEquals(13, total);
        assertTrue(components.stream().anyMatch(c ->
                c.vertices().contains("role:ADMIN") && c.vertices().contains("permission:EVENT_READ")));

        GraphQueryService limited = new GraphQueryService(provider, guard, 1);
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                limited::connectedComponents
        );
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exception.getStatusCode());
    }

    @Test
    void deepBenchmarkRunsWarmupAndCleansUpTemporaryVertices() {
        GraphQueryService.BenchmarkResponse response =
                queryService.benchmarkDeep(10, 5, 3, 1);

        assertEquals(10, response.createdVertices());
        assertEquals(9, response.createdEdges());
        assertEquals(1, response.warmupRuns());
        assertEquals(3, response.measuredRuns());
        assertEquals(6, response.processedVertices());
        assertEquals(5, response.processedEdges());
        assertTrue(response.minMs() <= response.medianMs());
        assertTrue(response.medianMs() <= response.p95Ms());
        assertTrue(response.p95Ms() <= response.maxMs());

        long leftover = graph.traversal()
                .V()
                .hasLabel("BenchmarkNode")
                .count()
                .next();
        assertEquals(0L, leftover);
    }

    @Test
    void deepBenchmarkSuiteRunsSeveralDepthsOnOneChainAndCleansUp() {
        GraphQueryService.BenchmarkSuiteResponse response =
                queryService.benchmarkDeepSuite(10, List.of(2, 5), 3, 1);

        assertEquals(10, response.createdVertices());
        assertEquals(9, response.createdEdges());
        assertEquals(1, response.warmupRuns());
        assertEquals(3, response.measuredRuns());
        assertEquals(2, response.results().size());
        assertEquals(3, response.results().get(0).processedVertices());
        assertEquals(2, response.results().get(0).processedEdges());
        assertEquals(6, response.results().get(1).processedVertices());
        assertEquals(5, response.results().get(1).processedEdges());

        long leftover = graph.traversal()
                .V()
                .hasLabel("BenchmarkNode")
                .count()
                .next();
        assertEquals(0L, leftover);
    }

    @Test
    void statisticsSeparatesDomainAndBenchmarkElements() {
        projectionService.synchronize();

        Map<String, Object> statistics = queryService.statistics();
        assertEquals(13L, statistics.get("domainVertices"));
        assertEquals(12L, statistics.get("domainEdges"));
        assertEquals(0L, statistics.get("benchmarkVertices"));
        assertEquals(0L, statistics.get("benchmarkEdges"));
    }

    @Test
    void synchronizeBuildsDedupedGenreProjectionAndReconcileTracksGenreElements() {
        event1.setGenres(List.of("Drama", "drama", "classic"));
        event2.setGenres(List.of("drama", "fantasy", "fantasy"));
        events = List.of(event1, event2);

        Map<String, Object> result = projectionService.synchronize();

        assertEquals("synchronized", result.get("status"));
        assertEquals(16L, result.get("vertices"));
        assertEquals(16L, result.get("edges"));
        assertEquals(16, result.get("createdVertices"));
        assertEquals(16, result.get("createdEdges"));
        assertEquals(3L, graph.traversal().V().hasLabel("Genre").count().next());
        assertEquals(4L, graph.traversal().E().hasLabel("HAS_GENRE").count().next());
        assertEquals(
                1L,
                graph.traversal().V().has("stableId", "genre:drama").count().next()
        );

        Map<String, Object> reconcile = projectionService.reconcile();
        assertEquals("consistent", reconcile.get("status"));
        assertEquals(true, reconcile.get("consistent"));
        assertEquals(16, reconcile.get("expectedVertices"));
        assertEquals(16, reconcile.get("actualVertices"));
        assertEquals(16, reconcile.get("expectedEdges"));
        assertEquals(16, reconcile.get("actualEdges"));

        Map<String, Object> secondSync = projectionService.synchronize();
        assertEquals(0, secondSync.get("createdVertices"));
        assertEquals(0, secondSync.get("updatedVertices"));
        assertEquals(0, secondSync.get("createdEdges"));
        assertEquals(0, secondSync.get("deletedEdges"));
        assertEquals(16L, secondSync.get("vertices"));
        assertEquals(16L, secondSync.get("edges"));
        assertEquals(true, projectionService.reconcile().get("consistent"));

        graph.traversal().E().has("stableId", "has-genre:event-1:genre:classic").drop().iterate();
        graph.traversal().V().has("stableId", "genre:fantasy").drop().iterate();
        graph.tx().commit();
        Map<String, Object> drifted = projectionService.reconcile();
        assertEquals(false, drifted.get("consistent"));
        assertEquals(2, drifted.get("missingEdgeCount"));
        assertEquals(1, drifted.get("missingVertexCount"));

        projectionService.synchronize();
        Map<String, Object> repaired = projectionService.reconcile();
        assertEquals(true, repaired.get("consistent"));
        assertEquals(16, repaired.get("actualVertices"));
        assertEquals(16, repaired.get("actualEdges"));
    }

    @Test
    void genreComponentsGroupBooksSharingOrChainingGenres() {
        Event event3 = new Event("Book Three", "Description", "Author Three", "Category", 2);
        event3.setId("event-3");
        event3.setCreatedAt(LocalDateTime.of(2026, 1, 5, 12, 0));
        Event event4 = new Event("Book Four", "Description", "Author Four", "Category", 1);
        event4.setId("event-4");
        event4.setCreatedAt(LocalDateTime.of(2026, 1, 6, 12, 0));

        event1.setGenres(List.of("drama"));
        event2.setGenres(List.of("drama", "classic"));
        event3.setGenres(List.of("classic", "fantasy"));
        event4.setGenres(List.of("science"));
        events = List.of(event1, event2, event3, event4);
        actions = List.of();

        projectionService.synchronize();

        List<GraphQueryService.ComponentResponse> components =
                queryService.genreComponents();
        assertEquals(2, components.size());

        GraphQueryService.ComponentResponse mainComponent = components.stream()
                .filter(component -> component.vertices().contains("event:event-1"))
                .findFirst()
                .orElseThrow();
        assertTrue(mainComponent.vertices().contains("event:event-2"));
        assertTrue(mainComponent.vertices().contains("event:event-3"));
        assertTrue(mainComponent.vertices().contains("genre:drama"));
        assertTrue(mainComponent.vertices().contains("genre:classic"));
        assertTrue(mainComponent.vertices().contains("genre:fantasy"));
        assertFalse(mainComponent.vertices().contains("event:event-4"));
        assertEquals(mainComponent.vertices().size(), mainComponent.size());

        GraphQueryService.ComponentResponse scienceComponent = components.stream()
                .filter(component -> component.vertices().contains("event:event-4"))
                .findFirst()
                .orElseThrow();
        assertTrue(scienceComponent.vertices().contains("genre:science"));
        assertEquals(2, scienceComponent.size());

        assertEquals(
                components.size(),
                queryService.genreConnectedComponents().size()
        );

        GraphQueryService limited = new GraphQueryService(provider, guard, 1);
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                limited::genreComponents
        );
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exception.getStatusCode());
    }

    @Test
    void recommendationsSuggestBooksFromGenreComponentsOfViewedBooks() {
        Event event3 = new Event("Book Three", "Description", "Author Three", "Category", 2);
        event3.setId("event-3");
        event3.setCreatedAt(LocalDateTime.of(2026, 1, 5, 12, 0));
        Event event4 = new Event("Book Four", "Description", "Author Four", "Category", 1);
        event4.setId("event-4");
        event4.setCreatedAt(LocalDateTime.of(2026, 1, 6, 12, 0));

        event1.setGenres(List.of("drama", "classic"));
        event2.setGenres(List.of("drama", "classic", "adventure"));
        event3.setGenres(List.of("adventure", "fantasy"));
        event4.setGenres(List.of("science"));
        events = List.of(event1, event2, event3, event4);

        ObjectNode viewAction = new ObjectMapper().createObjectNode();
        viewAction.put("_id", "action-view-1");
        viewAction.put("type", "action");
        viewAction.put("action", "VIEW");
        viewAction.put("userId", "reader");
        viewAction.put("eventId", "event-1");
        viewAction.put("changedAt", "2026-01-07T12:00:00");
        actions = List.of(viewAction);

        projectionService.synchronize();

        assertTrue(graph.traversal()
                .V()
                .has("stableId", "user:reader")
                .out("INTERESTED_IN")
                .has("stableId", "event:event-1")
                .hasNext());

        List<GraphQueryService.RecommendationResponse> recommendations =
                queryService.recommendations("reader");

        assertEquals(2, recommendations.size());
        GraphQueryService.RecommendationResponse direct = recommendations.stream()
                .filter(recommendation -> recommendation.stableId().equals("event:event-2"))
                .findFirst()
                .orElseThrow();
        assertEquals(2, direct.score());
        assertEquals(List.of("classic", "drama"), direct.matchedGenres());
        assertEquals(List.of("adventure", "classic", "drama"), direct.genres());
        assertEquals("Book Two", direct.title());
        assertEquals("event-2", direct.sourceId());

        GraphQueryService.RecommendationResponse transitive = recommendations.stream()
                .filter(recommendation -> recommendation.stableId().equals("event:event-3"))
                .findFirst()
                .orElseThrow();
        assertEquals(1, transitive.score());
        assertTrue(transitive.matchedGenres().isEmpty());
        assertEquals(List.of("adventure", "fantasy"), transitive.genres());

        assertFalse(recommendations.stream()
                .anyMatch(recommendation -> recommendation.stableId().equals("event:event-1")));
        assertFalse(recommendations.stream()
                .anyMatch(recommendation -> recommendation.stableId().equals("event:event-4")));

        assertTrue(queryService.recommendations("admin").isEmpty());

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> queryService.recommendations("missing")
        );
        assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
    }

    @Test
    void recommendationsUseOnlyMostViewedBookComponent() {
        Event event3 = new Event("Book Three", "Description", "Author Three", "Category", 2);
        event3.setId("event-3");
        event3.setCreatedAt(LocalDateTime.of(2026, 1, 5, 12, 0));
        Event event4 = new Event("Book Four", "Description", "Author Four", "Category", 1);
        event4.setId("event-4");
        event4.setCreatedAt(LocalDateTime.of(2026, 1, 6, 12, 0));
        Event event5 = new Event("Book Five", "Description", "Author Five", "Category", 1);
        event5.setId("event-5");
        event5.setCreatedAt(LocalDateTime.of(2026, 1, 7, 12, 0));

        event1.setGenres(List.of("drama"));
        event2.setGenres(List.of("science"));
        event3.setGenres(List.of("drama"));
        event4.setGenres(List.of("science"));
        event5.setGenres(List.of("drama"));
        events = List.of(event1, event2, event3, event4, event5);

        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> viewActions = new java.util.ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            ObjectNode view = mapper.createObjectNode();
            view.put("_id", "view-event-1-" + i);
            view.put("type", "action");
            view.put("action", "VIEW");
            view.put("userId", "reader");
            view.put("eventId", "event-1");
            view.put("changedAt", "2026-01-08T10:0" + i + ":00");
            viewActions.add(view);
        }
        for (int i = 1; i <= 3; i++) {
            ObjectNode view = mapper.createObjectNode();
            view.put("_id", "view-event-2-" + i);
            view.put("type", "action");
            view.put("action", "VIEW");
            view.put("userId", "reader");
            view.put("eventId", "event-2");
            view.put("changedAt", "2026-01-09T11:0" + i + ":00");
            viewActions.add(view);
        }
        actions = viewActions;

        projectionService.synchronize();

        assertEquals(
                3,
                ((Number) graph.traversal()
                        .V()
                        .has("stableId", "user:reader")
                        .outE("INTERESTED_IN")
                        .has("stableId", "interested-in:reader:event-2")
                        .values("viewCount")
                        .next()).intValue()
        );
        assertEquals(
                2,
                ((Number) graph.traversal()
                        .V()
                        .has("stableId", "user:reader")
                        .outE("INTERESTED_IN")
                        .has("stableId", "interested-in:reader:event-1")
                        .values("viewCount")
                        .next()).intValue()
        );
        assertEquals(true, projectionService.reconcile().get("consistent"));

        List<GraphQueryService.RecommendationResponse> recommendations =
                queryService.recommendations("reader");
        assertEquals(1, recommendations.size());
        assertEquals("event:event-4", recommendations.get(0).stableId());
        assertEquals(List.of("science"), recommendations.get(0).matchedGenres());
        assertFalse(recommendations.stream()
                .anyMatch(recommendation -> recommendation.stableId().equals("event:event-3")));
        assertFalse(recommendations.stream()
                .anyMatch(recommendation -> recommendation.stableId().equals("event:event-5")));
    }

    @Test
    void booksWithoutGenresShareOneNoGenreComponentAndRecommendEachOther() {
        event1.setGenres(List.of());
        event2.setGenres(List.of());
        events = List.of(event1, event2);

        ObjectNode viewAction = new ObjectMapper().createObjectNode();
        viewAction.put("_id", "action-view-no-genre");
        viewAction.put("type", "action");
        viewAction.put("action", "VIEW");
        viewAction.put("userId", "reader");
        viewAction.put("eventId", "event-1");
        actions = List.of(viewAction);

        projectionService.synchronize();

        List<GraphQueryService.ComponentResponse> components =
                queryService.genreComponents();
        assertEquals(1, components.size());
        GraphQueryService.ComponentResponse noGenre = components.get(0);
        assertEquals("no-genre", noGenre.componentId());
        assertEquals(2, noGenre.size());
        assertTrue(noGenre.vertices().contains("event:event-1"));
        assertTrue(noGenre.vertices().contains("event:event-2"));

        List<GraphQueryService.RecommendationResponse> recommendations =
                queryService.recommendations("reader");
        assertEquals(1, recommendations.size());
        assertEquals("event:event-2", recommendations.get(0).stableId());
        assertEquals(1, recommendations.get(0).score());
        assertTrue(recommendations.get(0).matchedGenres().isEmpty());
        assertTrue(recommendations.get(0).genres().isEmpty());
    }

    private static final class TestGraphProvider extends JanusGraphProvider {
        private final JanusGraph testGraph;

        private TestGraphProvider(JanusGraph testGraph) {
            super(
                    "localhost",
                    9042,
                    "datacenter1",
                    "test",
                    1,
                    "QUORUM",
                    "QUORUM",
                    new JanusGraphSchemaInitializer()
            );
            this.testGraph = testGraph;
        }

        @Override
        public synchronized JanusGraph get() {
            return testGraph;
        }

        @Override
        public synchronized boolean isAvailable() {
            return true;
        }
    }

    private static final class FakeEventRepository extends CouchDbEventRepository {
        private final Supplier<List<Event>> supplier;

        private FakeEventRepository(CouchDbClient couch, Supplier<List<Event>> supplier) {
            super(couch);
            this.supplier = supplier;
        }

        @Override
        public List<Event> findAll() {
            return supplier.get();
        }
    }

    private static final class FakeCouchDbClient extends CouchDbClient {
        private Supplier<List<JsonNode>> documents = List::of;

        private FakeCouchDbClient() {
            super(
                    "http://localhost:5984",
                    "admin",
                    "admin",
                    "library",
                    new ObjectMapper()
            );
        }

        private void setDocuments(Supplier<List<JsonNode>> documents) {
            this.documents = documents;
        }

        @Override
        public List<JsonNode> findAll(
                Map<String, Object> selector,
                List<Map<String, String>> sort,
                int pageSize
        ) {
            return documents.get();
        }
    }
}
