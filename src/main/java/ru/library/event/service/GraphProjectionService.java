package ru.library.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Property;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.JanusGraph;
import org.springframework.stereotype.Service;
import ru.library.event.config.GraphAccessGuard;
import ru.library.event.config.JanusGraphProvider;
import ru.library.event.couch.CouchDbClient;
import ru.library.event.model.Event;
import ru.library.event.model.UserAccount;
import ru.library.event.model.UserRole;
import ru.library.event.repository.CouchDbEventRepository;
import ru.library.event.repository.UserAccountRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class GraphProjectionService {

    private static final int MAX_DIFF_SAMPLE = 100;
    private static final int SYNC_BATCH_SIZE = 200;
    private static final int COUCH_PAGE_SIZE = 1000;

    private final JanusGraphProvider graphProvider;
    private final GraphAccessGuard graphAccessGuard;
    private final UserAccountRepository userRepository;
    private final CouchDbEventRepository eventRepository;
    private final CouchDbClient couch;

    private final Object statusLock = new Object();
    private Map<String, Object> syncStatus = new LinkedHashMap<>(Map.of("state", "never"));

    public GraphProjectionService(
            JanusGraphProvider graphProvider,
            GraphAccessGuard graphAccessGuard,
            UserAccountRepository userRepository,
            CouchDbEventRepository eventRepository,
            CouchDbClient couch
    ) {
        this.graphProvider = graphProvider;
        this.graphAccessGuard = graphAccessGuard;
        this.userRepository = userRepository;
        this.eventRepository = eventRepository;
        this.couch = couch;
    }

    public Map<String, Object> projectionStatus() {
        synchronized (statusLock) {
            return new LinkedHashMap<>(syncStatus);
        }
    }

    public synchronized Map<String, Object> synchronize() {
        String startedAt = Instant.now().toString();
        long startedNanos = System.nanoTime();
        recordStatus(stateMap("running", startedAt, null));

        try {
            SourceData source = loadSourceData();
            ExpectedGraph expected = buildExpectedGraph(source);

            SyncApply syncApply = graphAccessGuard.write(() -> {
                JanusGraph graph = graphProvider.get();
                ApplyStats stats = applyExpectedGraph(graph, expected);
                Map<String, Object> counts = readGraphCounts(graph);
                return new SyncApply(stats, counts);
            });

            ApplyStats stats = syncApply.stats();
            Map<String, Object> graphCounts = syncApply.counts();

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "synchronized");
            result.put("synchronizedAt", Instant.now().toString());
            result.put("syncMode", "incremental-upsert");
            result.put("durationMs", (System.nanoTime() - startedNanos) / 1_000_000.0);
            result.put("sourceUsers", source.users().size());
            result.put("sourceEvents", source.events().size());
            result.put("sourceActions", source.actions().size());
            result.put("vertices", graphCounts.get("vertices"));
            result.put("edges", graphCounts.get("edges"));
            result.put("createdVertices", stats.createdVertices());
            result.put("updatedVertices", stats.updatedVertices());
            result.put("deletedVertices", stats.deletedVertices());
            result.put("createdEdges", stats.createdEdges());
            result.put("deletedEdges", stats.deletedEdges());
            result.put("createdEventRelations", expected.createdEventRelations());
            result.put("storageBackend", "ScyllaDB");
            result.put("graphDatabase", "JanusGraph");

            Map<String, Object> finished = stateMap("success", startedAt, Instant.now().toString());
            finished.put("result", result);
            recordStatus(finished);
            return result;
        } catch (RuntimeException exception) {
            Map<String, Object> failed = stateMap("failed", startedAt, Instant.now().toString());
            failed.put("error", exception.getMessage());
            recordStatus(failed);
            throw exception;
        }
    }

    /**
     * Read-only reconciliation of the JanusGraph projection against PostgreSQL/CouchDB.
     * Compares stable identifiers, labels, properties and edge endpoints without modifying the graph.
     */
    public Map<String, Object> reconcile() {
        SourceData source = loadSourceData();
        ExpectedGraph expected = buildExpectedGraph(source);

        ActualGraphSnapshot snapshot = graphAccessGuard.read(() -> {
            Map<String, ActualVertex> actualVertices = new LinkedHashMap<>();
            Map<String, ExpectedEdge> actualEdges = new LinkedHashMap<>();
            JanusGraph graph = graphProvider.get();

            try {
                GraphTraversalSource g = graph.traversal();

                g.V().forEachRemaining(vertex -> {
                    if ("BenchmarkNode".equals(vertex.label())) {
                        return;
                    }

                    String stableId = stringProperty(vertex, "stableId");
                    if (stableId == null) {
                        return;
                    }

                    Map<String, Object> properties = new LinkedHashMap<>();
                    vertex.properties().forEachRemaining(property ->
                            properties.put(property.key(), property.value())
                    );

                    actualVertices.put(
                            stableId,
                            new ActualVertex(vertex.label(), properties)
                    );
                });

                g.E().forEachRemaining(edge -> {
                    if ("BENCHMARK_LINK".equals(edge.label())) {
                        return;
                    }

                    String stableId = stringProperty(edge, "stableId");
                    if (stableId == null) {
                        return;
                    }

                    Map<String, Object> properties = new LinkedHashMap<>();
                    edge.properties().forEachRemaining(property -> {
                        if (!"stableId".equals(property.key())) {
                            properties.put(property.key(), property.value());
                        }
                    });

                    actualEdges.put(
                            stableId,
                            new ExpectedEdge(
                                    edge.label(),
                                    stringProperty(edge.outVertex(), "stableId"),
                                    stringProperty(edge.inVertex(), "stableId"),
                                    properties
                            )
                    );
                });

                graph.tx().commit();
            } catch (Exception exception) {
                rollbackQuietly(graph);
                throw new IllegalStateException(
                        "Graph reconciliation failed",
                        exception
                );
            }

            return new ActualGraphSnapshot(actualVertices, actualEdges);
        });

        Map<String, ActualVertex> actualVertices = snapshot.vertices();
        Map<String, ExpectedEdge> actualEdges = snapshot.edges();

        List<String> missingVertices = new ArrayList<>();
        List<String> extraVertices = new ArrayList<>();
        List<Map<String, Object>> propertyMismatches = new ArrayList<>();
        List<String> missingEdges = new ArrayList<>();
        List<String> extraEdges = new ArrayList<>();
        List<Map<String, Object>> edgeMismatches = new ArrayList<>();

        int missingVertexCount = 0;
        int extraVertexCount = 0;
        int propertyMismatchCount = 0;
        int missingEdgeCount = 0;
        int extraEdgeCount = 0;
        int edgeMismatchCount = 0;

        for (Map.Entry<String, ExpectedVertex> entry : expected.vertices().entrySet()) {
            String stableId = entry.getKey();
            ExpectedVertex expectedVertex = entry.getValue();
            ActualVertex actualVertex = actualVertices.get(stableId);

            if (actualVertex == null) {
                missingVertexCount++;
                if (missingVertices.size() < MAX_DIFF_SAMPLE) {
                    missingVertices.add(stableId);
                }
                continue;
            }

            if (!Objects.equals(expectedVertex.label(), actualVertex.label())) {
                propertyMismatchCount++;
                addMismatch(
                        propertyMismatches,
                        stableId,
                        "label",
                        expectedVertex.label(),
                        actualVertex.label()
                );
            }

            for (Map.Entry<String, Object> property : expectedVertex.properties().entrySet()) {
                String key = property.getKey();
                Object expectedValue = property.getValue();
                Object actualValue = actualVertex.properties().get(key);

                if (!Objects.equals(expectedValue, actualValue)) {
                    propertyMismatchCount++;
                    addMismatch(
                            propertyMismatches,
                            stableId,
                            key,
                            expectedValue,
                            actualValue
                    );
                }
            }

            for (Map.Entry<String, Object> actualProperty : actualVertex.properties().entrySet()) {
                if (!expectedVertex.properties().containsKey(actualProperty.getKey())) {
                    propertyMismatchCount++;
                    addMismatch(
                            propertyMismatches,
                            stableId,
                            actualProperty.getKey(),
                            null,
                            actualProperty.getValue()
                    );
                }
            }
        }

        for (String stableId : actualVertices.keySet()) {
            if (!expected.vertices().containsKey(stableId)) {
                extraVertexCount++;
                if (extraVertices.size() < MAX_DIFF_SAMPLE) {
                    extraVertices.add(stableId);
                }
            }
        }

        for (Map.Entry<String, ExpectedEdge> entry : expected.edges().entrySet()) {
            String stableId = entry.getKey();
            ExpectedEdge expectedEdge = entry.getValue();
            ExpectedEdge actualEdge = actualEdges.get(stableId);

            if (actualEdge == null) {
                missingEdgeCount++;
                if (missingEdges.size() < MAX_DIFF_SAMPLE) {
                    missingEdges.add(stableId);
                }
                continue;
            }

            if (!Objects.equals(expectedEdge, actualEdge)) {
                edgeMismatchCount++;
                if (edgeMismatches.size() < MAX_DIFF_SAMPLE) {
                    Map<String, Object> mismatch = new LinkedHashMap<>();
                    mismatch.put("stableId", stableId);
                    mismatch.put("expected", expectedEdge);
                    mismatch.put("actual", actualEdge);
                    edgeMismatches.add(mismatch);
                }
            }
        }

        for (String stableId : actualEdges.keySet()) {
            if (!expected.edges().containsKey(stableId)) {
                extraEdgeCount++;
                if (extraEdges.size() < MAX_DIFF_SAMPLE) {
                    extraEdges.add(stableId);
                }
            }
        }

        boolean consistent = missingVertexCount == 0
                && extraVertexCount == 0
                && propertyMismatchCount == 0
                && missingEdgeCount == 0
                && extraEdgeCount == 0
                && edgeMismatchCount == 0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", consistent ? "consistent" : "inconsistent");
        result.put("consistent", consistent);
        result.put("checkedAt", Instant.now().toString());
        result.put("sourceUsers", source.users().size());
        result.put("sourceEvents", source.events().size());
        result.put("sourceActions", source.actions().size());
        result.put("expectedVertices", expected.vertices().size());
        result.put("expectedEdges", expected.edges().size());
        result.put("actualVertices", actualVertices.size());
        result.put("actualEdges", actualEdges.size());
        result.put("missingVertexCount", missingVertexCount);
        result.put("missingVertices", missingVertices);
        result.put("extraVertexCount", extraVertexCount);
        result.put("extraVertices", extraVertices);
        result.put("propertyMismatchCount", propertyMismatchCount);
        result.put("propertyMismatches", propertyMismatches);
        result.put("missingEdgeCount", missingEdgeCount);
        result.put("missingEdges", missingEdges);
        result.put("extraEdgeCount", extraEdgeCount);
        result.put("extraEdges", extraEdges);
        result.put("edgeMismatchCount", edgeMismatchCount);
        result.put("edgeMismatches", edgeMismatches);
        return result;
    }

    private ApplyStats applyExpectedGraph(JanusGraph graph, ExpectedGraph expected) {
        int createdVertices = 0;
        int updatedVertices = 0;
        int deletedVertices = 0;
        int createdEdges = 0;
        int deletedEdges = 0;

        // Phase 1: upsert domain vertices in batches, without dropping the whole graph.
        List<Map.Entry<String, ExpectedVertex>> vertexEntries =
                new ArrayList<>(expected.vertices().entrySet());

        for (int start = 0; start < vertexEntries.size(); start += SYNC_BATCH_SIZE) {
            int end = Math.min(start + SYNC_BATCH_SIZE, vertexEntries.size());

            try {
                GraphTraversalSource g = graph.traversal();

                for (int i = start; i < end; i++) {
                    Map.Entry<String, ExpectedVertex> entry = vertexEntries.get(i);
                    String stableId = entry.getKey();
                    ExpectedVertex expectedVertex = entry.getValue();
                    Vertex vertex = g.V().has("stableId", stableId).tryNext().orElse(null);

                    if (vertex == null) {
                        createVertex(graph, stableId, expectedVertex);
                        createdVertices++;
                        continue;
                    }

                    if (!expectedVertex.label().equals(vertex.label())) {
                        vertex.remove();
                        createVertex(graph, stableId, expectedVertex);
                        updatedVertices++;
                        continue;
                    }

                    if (syncVertexProperties(vertex, expectedVertex.properties())) {
                        updatedVertices++;
                    }
                }

                graph.tx().commit();
            } catch (Exception exception) {
                rollbackQuietly(graph);
                throw new IllegalStateException(
                        "Graph vertex synchronization batch failed",
                        exception
                );
            }
        }

        // Phase 2: upsert domain edges in batches.
        List<Map.Entry<String, ExpectedEdge>> edgeEntries =
                new ArrayList<>(expected.edges().entrySet());

        for (int start = 0; start < edgeEntries.size(); start += SYNC_BATCH_SIZE) {
            int end = Math.min(start + SYNC_BATCH_SIZE, edgeEntries.size());

            try {
                GraphTraversalSource g = graph.traversal();

                for (int i = start; i < end; i++) {
                    Map.Entry<String, ExpectedEdge> entry = edgeEntries.get(i);
                    String stableId = entry.getKey();
                    ExpectedEdge expectedEdge = entry.getValue();

                    Vertex from = g.V()
                            .has("stableId", expectedEdge.fromStableId())
                            .tryNext()
                            .orElse(null);
                    Vertex to = g.V()
                            .has("stableId", expectedEdge.toStableId())
                            .tryNext()
                            .orElse(null);

                    if (from == null || to == null) {
                        continue;
                    }

                    Edge existing = g.E()
                            .has("stableId", stableId)
                            .tryNext()
                            .orElse(null);

                    if (existing == null) {
                        createEdge(
                                from,
                                to,
                                expectedEdge.label(),
                                stableId,
                                expectedEdge.properties()
                        );
                        createdEdges++;
                    } else {
                        boolean valid = expectedEdge.label().equals(existing.label())
                                && existing.outVertex().id().equals(from.id())
                                && existing.inVertex().id().equals(to.id());

                        if (!valid) {
                            existing.remove();
                            deletedEdges++;
                            createEdge(
                                    from,
                                    to,
                                    expectedEdge.label(),
                                    stableId,
                                    expectedEdge.properties()
                            );
                            createdEdges++;
                        } else {
                            syncEdgeProperties(existing, expectedEdge.properties());
                        }
                    }
                }

                graph.tx().commit();
            } catch (Exception exception) {
                rollbackQuietly(graph);
                throw new IllegalStateException(
                        "Graph edge synchronization batch failed",
                        exception
                );
            }
        }

        // Phase 3: remove orphan/duplicate domain edges and orphan domain vertices.
        try {
            GraphTraversalSource g = graph.traversal();
            Set<String> seenEdgeIds = new HashSet<>();

            for (Edge edge : g.E().toList()) {
                if ("BENCHMARK_LINK".equals(edge.label())) {
                    continue;
                }

                String stableId = stringProperty(edge, "stableId");
                ExpectedEdge expectedEdge = stableId == null
                        ? null
                        : expected.edges().get(stableId);

                String actualFrom = stringProperty(edge.outVertex(), "stableId");
                String actualTo = stringProperty(edge.inVertex(), "stableId");

                boolean valid = expectedEdge != null
                        && expectedEdge.label().equals(edge.label())
                        && Objects.equals(expectedEdge.fromStableId(), actualFrom)
                        && Objects.equals(expectedEdge.toStableId(), actualTo)
                        && seenEdgeIds.add(stableId);

                if (!valid) {
                    edge.remove();
                    deletedEdges++;
                }
            }

            for (Vertex vertex : g.V().toList()) {
                if ("BenchmarkNode".equals(vertex.label())) {
                    continue;
                }

                String stableId = stringProperty(vertex, "stableId");
                if (stableId == null || !expected.vertices().containsKey(stableId)) {
                    vertex.remove();
                    deletedVertices++;
                }
            }

            graph.tx().commit();
        } catch (Exception exception) {
            rollbackQuietly(graph);
            throw new IllegalStateException(
                    "Graph orphan cleanup failed",
                    exception
            );
        }

        return new ApplyStats(
                createdVertices,
                updatedVertices,
                deletedVertices,
                createdEdges,
                deletedEdges
        );
    }

    private void createVertex(
            JanusGraph graph,
            String stableId,
            ExpectedVertex expectedVertex
    ) {
        Vertex vertex = graph.addVertex(T.label, expectedVertex.label());
        expectedVertex.properties().forEach(vertex::property);
    }

    private boolean syncVertexProperties(
            Vertex vertex,
            Map<String, Object> expectedProperties
    ) {
        boolean changed = false;
        Set<String> actualKeys = new HashSet<>();
        vertex.properties().forEachRemaining(property -> actualKeys.add(property.key()));

        for (Map.Entry<String, Object> entry : expectedProperties.entrySet()) {
            String key = entry.getKey();
            Object expectedValue = entry.getValue();
            Object actualValue = propertyValue(vertex, key);

            if (!Objects.equals(expectedValue, actualValue)) {
                vertex.property(key, expectedValue);
                changed = true;
            }
        }

        for (String actualKey : actualKeys) {
            if (!expectedProperties.containsKey(actualKey)) {
                vertex.property(actualKey).remove();
                changed = true;
            }
        }

        return changed;
    }

    private void createEdge(
            Vertex from,
            Vertex to,
            String label,
            String stableId,
            Map<String, Object> properties
    ) {
        Edge edge = from.addEdge(label, to);
        edge.property("stableId", stableId);
        if (properties != null) {
            properties.forEach(edge::property);
        }
    }

    private void syncEdgeProperties(
            Edge edge,
            Map<String, Object> expectedProperties
    ) {
        Map<String, Object> expected = expectedProperties == null
                ? Map.of()
                : expectedProperties;
        Set<String> actualKeys = new HashSet<>();
        edge.properties().forEachRemaining(property -> {
            if (!"stableId".equals(property.key())) {
                actualKeys.add(property.key());
            }
        });

        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            String key = entry.getKey();
            Object expectedValue = entry.getValue();
            Object actualValue = propertyValue(edge, key);
            if (!Objects.equals(expectedValue, actualValue)) {
                edge.property(key, expectedValue);
            }
        }

        for (String actualKey : actualKeys) {
            if (!expected.containsKey(actualKey)) {
                edge.property(actualKey).remove();
            }
        }
    }

    private Map<String, Object> readGraphCounts(JanusGraph graph) {
        try {
            GraphTraversalSource g = graph.traversal();
            long vertices = g.V().count().next();
            long edges = g.E().count().next();
            graph.tx().commit();

            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("vertices", vertices);
            counts.put("edges", edges);
            return counts;
        } catch (Exception exception) {
            rollbackQuietly(graph);
            throw new IllegalStateException(
                    "Cannot read graph statistics after synchronization",
                    exception
            );
        }
    }

    private SourceData loadSourceData() {
        List<UserAccount> users = userRepository.findAll();
        List<Event> events = eventRepository.findAll();

        List<JsonNode> actions = couch.findAll(
                Map.of("type", "action"),
                List.of(),
                COUCH_PAGE_SIZE
        );

        return new SourceData(users, events, actions);
    }

    private ExpectedGraph buildExpectedGraph(SourceData source) {
        Map<String, ExpectedVertex> vertices = new LinkedHashMap<>();
        Map<String, ExpectedEdge> edges = new LinkedHashMap<>();

        Set<String> userIds = new HashSet<>();
        Set<String> eventIds = new HashSet<>();

        source.users().forEach(user -> userIds.add(user.getId()));
        source.events().forEach(event -> eventIds.add(event.getId()));

        addNamedVertex(vertices, "Role", "role:USER", "USER", "Пользователь");
        addNamedVertex(vertices, "Role", "role:LIBRARIAN", "LIBRARIAN", "Библиотекарь");
        addNamedVertex(vertices, "Role", "role:ADMIN", "ADMIN", "Администратор");

        addNamedVertex(vertices, "Permission", "permission:EVENT_READ", "EVENT_READ", "Просмотр событий");
        addNamedVertex(vertices, "Permission", "permission:EVENT_CREATE", "EVENT_CREATE", "Создание событий");
        addNamedVertex(vertices, "Permission", "permission:EVENT_UPDATE", "EVENT_UPDATE", "Изменение событий");
        addNamedVertex(vertices, "Permission", "permission:EVENT_DELETE", "EVENT_DELETE", "Удаление событий");
        addNamedVertex(vertices, "Permission", "permission:USER_MANAGE", "USER_MANAGE", "Управление пользователями");
        addNamedVertex(vertices, "Permission", "permission:ROLE_MANAGE", "ROLE_MANAGE", "Управление ролями");

        Set<String> roleCodes = Set.of("USER", "LIBRARIAN", "ADMIN");

        for (UserAccount user : source.users()) {
            String role = user.getRole() == null
                    ? UserRole.USER.name()
                    : user.getRole().name();

            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("sourceId", user.getId());
            properties.put("name", user.getDisplayName());
            properties.put("roleName", role);
            if (user.getCreatedAt() != null) {
                properties.put("createdAt", user.getCreatedAt().toString());
            }

            addVertex(vertices, "User", "user:" + user.getId(), properties);

            String effectiveRole = roleCodes.contains(role) ? role : "USER";
            edges.put(
                    "has-role:" + user.getId() + ":" + role,
                    new ExpectedEdge(
                            "HAS_ROLE",
                            "user:" + user.getId(),
                            "role:" + effectiveRole
                    )
            );
        }

        for (Event event : source.events()) {
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("sourceId", event.getId());
            properties.put("title", event.getTitle());
            properties.put("author", event.getAuthor());
            properties.put("category", event.getCategory());
            properties.put("availableCopies", event.getAvailableCopies());
            properties.put("schemaVersion", event.getSchemaVersion());
            if (event.getCreatedAt() != null) {
                properties.put("createdAt", event.getCreatedAt().toString());
            }

            addVertex(vertices, "Event", "event:" + event.getId(), properties);

            Set<String> eventGenreIds = new HashSet<>();

            if (event.getGenres() != null) {
                for (String rawGenre : event.getGenres()) {
                    if (rawGenre == null || rawGenre.isBlank()) {
                        continue;
                    }

                    String genre = rawGenre.trim();
                    String genreId = genreStableId(genre);

                    if (genreId == null || !eventGenreIds.add(genreId)) {
                        continue;
                    }

                    if (!vertices.containsKey(genreId)) {
                        Map<String, Object> genreProperties = new LinkedHashMap<>();
                        genreProperties.put("genreName", genre);
                        addVertex(vertices, "Genre", genreId, genreProperties);
                    }

                    edges.put(
                            "has-genre:" + event.getId() + ":" + genreId,
                            new ExpectedEdge(
                                    "HAS_GENRE",
                                    "event:" + event.getId(),
                                    genreId
                            )
                    );
                }
            }
        }

        edges.put(
                "inherits:ADMIN:LIBRARIAN",
                new ExpectedEdge("INHERITS_ROLE", "role:ADMIN", "role:LIBRARIAN")
        );
        edges.put(
                "inherits:LIBRARIAN:USER",
                new ExpectedEdge("INHERITS_ROLE", "role:LIBRARIAN", "role:USER")
        );

        edges.put(
                "grants:USER:EVENT_READ",
                new ExpectedEdge("GRANTS_PERMISSION", "role:USER", "permission:EVENT_READ")
        );
        edges.put(
                "grants:LIBRARIAN:EVENT_CREATE",
                new ExpectedEdge("GRANTS_PERMISSION", "role:LIBRARIAN", "permission:EVENT_CREATE")
        );
        edges.put(
                "grants:LIBRARIAN:EVENT_UPDATE",
                new ExpectedEdge("GRANTS_PERMISSION", "role:LIBRARIAN", "permission:EVENT_UPDATE")
        );
        edges.put(
                "grants:ADMIN:EVENT_DELETE",
                new ExpectedEdge("GRANTS_PERMISSION", "role:ADMIN", "permission:EVENT_DELETE")
        );
        edges.put(
                "grants:ADMIN:USER_MANAGE",
                new ExpectedEdge("GRANTS_PERMISSION", "role:ADMIN", "permission:USER_MANAGE")
        );
        edges.put(
                "grants:ADMIN:ROLE_MANAGE",
                new ExpectedEdge("GRANTS_PERMISSION", "role:ADMIN", "permission:ROLE_MANAGE")
        );

        Set<String> createdEdgeIds = new LinkedHashSet<>();
        Map<String, Integer> viewCounts = new LinkedHashMap<>();
        Map<String, String> lastViewedAt = new LinkedHashMap<>();

        for (JsonNode action : source.actions()) {
            String actionType = action.path("action").asText();
            String userId = action.path("userId").asText("");
            String eventId = action.path("eventId").asText("");

            if (!userIds.contains(userId) || !eventIds.contains(eventId)) {
                continue;
            }

            if ("CREATE".equalsIgnoreCase(actionType)) {
                String edgeId = "created-event:" + userId + ":" + eventId;

                if (!createdEdgeIds.add(edgeId)) {
                    continue;
                }

                edges.put(
                        edgeId,
                        new ExpectedEdge(
                                "CREATED_EVENT",
                                "user:" + userId,
                                "event:" + eventId
                        )
                );
            } else if ("VIEW".equalsIgnoreCase(actionType)) {
                String edgeId = "interested-in:" + userId + ":" + eventId;
                viewCounts.merge(edgeId, 1, Integer::sum);

                String changedAt = action.path("changedAt").asText("");
                if (!changedAt.isBlank()) {
                    lastViewedAt.merge(edgeId, changedAt, (left, right) ->
                            left.compareTo(right) >= 0 ? left : right
                    );
                }
            }
        }

        for (Map.Entry<String, Integer> entry : viewCounts.entrySet()) {
            String edgeId = entry.getKey();
            String[] parts = edgeId.split(":", 3);
            if (parts.length < 3) {
                continue;
            }

            Map<String, Object> edgeProperties = new LinkedHashMap<>();
            edgeProperties.put("viewCount", entry.getValue());
            if (lastViewedAt.containsKey(edgeId)) {
                edgeProperties.put("lastViewedAt", lastViewedAt.get(edgeId));
            }

            edges.put(
                    edgeId,
                    new ExpectedEdge(
                            "INTERESTED_IN",
                            "user:" + parts[1],
                            "event:" + parts[2],
                            edgeProperties
                    )
            );
        }

        return new ExpectedGraph(vertices, edges, createdEdgeIds.size());
    }

    private static String genreStableId(String genre) {
        String normalized = genre.trim().toLowerCase(Locale.ROOT);
        normalized = normalized.replaceAll("[^\\p{L}\\p{N}]+", "-");
        while (normalized.startsWith("-")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("-")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isBlank()) {
            return null;
        }
        return "genre:" + normalized;
    }

    private void addNamedVertex(
            Map<String, ExpectedVertex> vertices,
            String label,
            String stableId,
            String code,
            String name
    ) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("code", code);
        properties.put("name", name);
        addVertex(vertices, label, stableId, properties);
    }

    private void addVertex(
            Map<String, ExpectedVertex> vertices,
            String label,
            String stableId,
            Map<String, Object> properties
    ) {
        Map<String, Object> allProperties = new LinkedHashMap<>();
        allProperties.put("stableId", stableId);
        properties.forEach((key, value) -> {
            if (value != null) {
                allProperties.put(key, value);
            }
        });
        vertices.put(stableId, new ExpectedVertex(label, allProperties));
    }

    private void addMismatch(
            List<Map<String, Object>> mismatches,
            String stableId,
            String property,
            Object expectedValue,
            Object actualValue
    ) {
        if (mismatches.size() >= MAX_DIFF_SAMPLE) {
            return;
        }
        Map<String, Object> mismatch = new LinkedHashMap<>();
        mismatch.put("stableId", stableId);
        mismatch.put("property", property);
        mismatch.put("expected", expectedValue);
        mismatch.put("actual", actualValue);
        mismatches.add(mismatch);
    }

    private Map<String, Object> stateMap(
            String state,
            String startedAt,
            String finishedAt
    ) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", state);
        status.put("startedAt", startedAt);
        if (finishedAt != null) {
            status.put("finishedAt", finishedAt);
        }
        return status;
    }

    private void recordStatus(Map<String, Object> status) {
        synchronized (statusLock) {
            syncStatus = new LinkedHashMap<>(status);
        }
    }

    private Object propertyValue(Element element, String key) {
        Iterator<? extends Property<Object>> iterator = element.properties(key);
        if (!iterator.hasNext()) {
            return null;
        }
        return iterator.next().value();
    }

    private String stringProperty(Element element, String propertyName) {
        Iterator<? extends Property<Object>> iterator = element.properties(propertyName);

        if (!iterator.hasNext()) {
            return null;
        }

        Object value = iterator.next().value();
        return value == null ? null : String.valueOf(value);
    }

    private void rollbackQuietly(JanusGraph graph) {
        try {
            if (graph.tx().isOpen()) {
                graph.tx().rollback();
            }
        } catch (Exception ignored) {
            // Preserve the original exception.
        }
    }

    private record SourceData(
            List<UserAccount> users,
            List<Event> events,
            List<JsonNode> actions
    ) {
    }

    private record ExpectedVertex(
            String label,
            Map<String, Object> properties
    ) {
    }

    private record ExpectedEdge(
            String label,
            String fromStableId,
            String toStableId,
            Map<String, Object> properties
    ) {
        private ExpectedEdge(
                String label,
                String fromStableId,
                String toStableId
        ) {
            this(label, fromStableId, toStableId, Map.of());
        }
    }

    private record ActualVertex(
            String label,
            Map<String, Object> properties
    ) {
    }

    private record ExpectedGraph(
            Map<String, ExpectedVertex> vertices,
            Map<String, ExpectedEdge> edges,
            int createdEventRelations
    ) {
    }

    private record ApplyStats(
            int createdVertices,
            int updatedVertices,
            int deletedVertices,
            int createdEdges,
            int deletedEdges
    ) {
    }

    private record SyncApply(
            ApplyStats stats,
            Map<String, Object> counts
    ) {
    }

    private record ActualGraphSnapshot(
            Map<String, ActualVertex> vertices,
            Map<String, ExpectedEdge> edges
    ) {
    }
}
