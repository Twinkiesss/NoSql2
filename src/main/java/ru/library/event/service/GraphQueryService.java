package ru.library.event.service;

import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ConnectedComponent;
import org.apache.tinkerpop.gremlin.process.traversal.Path;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.util.Metrics;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalMetrics;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.janusgraph.core.JanusGraph;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.library.event.config.GraphAccessGuard;
import ru.library.event.config.JanusGraphProvider;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.both;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.in;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.out;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.outE;

@Service
public class GraphQueryService {

    private final JanusGraphProvider graphProvider;
    private final GraphAccessGuard graphAccessGuard;
    private final int maxComponentVertices;

    public GraphQueryService(
            JanusGraphProvider graphProvider,
            GraphAccessGuard graphAccessGuard,
            @Value("${janusgraph.components.max-vertices:10000}") int maxComponentVertices
    ) {
        this.graphProvider = graphProvider;
        this.graphAccessGuard = graphAccessGuard;
        this.maxComponentVertices = Math.max(1, maxComponentVertices);
    }

    public List<NeighborResponse> neighbors(
            String stableId,
            int depth
    ) {
        return neighbors(stableId, depth, "both");
    }

    public List<NeighborResponse> neighbors(
            String stableId,
            int depth,
            String direction
    ) {
        if (depth != 1 && depth != 2) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Depth must be 1 or 2"
            );
        }

        String normalizedDirection = direction == null
                ? "both"
                : direction.trim().toLowerCase();

        if (!Set.of("both", "out", "in").contains(normalizedDirection)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Direction must be both, out or in"
            );
        }

        return graphAccessGuard.read(() -> {
            JanusGraph graph = graphProvider.get();
            return inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();

                Vertex start = g.V()
                        .has("stableId", stableId)
                        .tryNext()
                        .orElseThrow(() -> new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Vertex not found: " + stableId
                        ));

                List<Path> paths = neighborPaths(
                        g,
                        start.id(),
                        depth,
                        normalizedDirection
                );

            Map<String, NeighborResponse> result = new LinkedHashMap<>();

                for (Path path : paths) {
                    Object last = path.objects().get(path.size() - 1);

                    if (!(last instanceof Vertex vertex)) {
                        continue;
                    }

                    String id = stringProperty(vertex, "stableId");

                    if (id == null) {
                        continue;
                    }

                    int distance = path.size() - 1;

                    NeighborResponse neighbor = new NeighborResponse(
                            id,
                            vertex.label(),
                            stringProperty(vertex, "name"),
                            stringProperty(vertex, "title"),
                            stringProperty(vertex, "code"),
                            distance
                    );

                    NeighborResponse previous = result.get(id);

                    if (previous == null || distance < previous.depth()) {
                        result.put(id, neighbor);
                    }
                }

                return new ArrayList<>(result.values());
            });
        });
    }

    private List<Path> neighborPaths(
            GraphTraversalSource g,
            Object startId,
            int depth,
            String direction
    ) {
        return switch (direction) {
            case "out" -> g.V(startId)
                    .repeat(out().simplePath())
                    .emit()
                    .times(depth)
                    .path()
                    .toList();
            case "in" -> g.V(startId)
                    .repeat(in().simplePath())
                    .emit()
                    .times(depth)
                    .path()
                    .toList();
            default -> g.V(startId)
                    .repeat(both().simplePath())
                    .emit()
                    .times(depth)
                    .path()
                    .toList();
        };
    }

    public List<String> effectivePermissions(String userId) {
        return graphAccessGuard.read(() -> {
            JanusGraph graph = graphProvider.get();

            return inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                String userStableId = "user:" + userId;

                boolean hasRole = g.V()
                        .has("stableId", userStableId)
                        .out("HAS_ROLE")
                        .limit(1)
                        .hasNext();

                if (!hasRole) {
                    throw new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "User not found in graph. Synchronize graph first."
                    );
                }

                List<String> permissions = g.V()
                        .has("stableId", userStableId)
                        .out("HAS_ROLE")
                        .union(
                                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.identity(),
                                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
                                        .repeat(out("INHERITS_ROLE").simplePath())
                                        .emit()
                        )
                        .out("GRANTS_PERMISSION")
                        .<String>values("code")
                        .dedup()
                        .toList();

                return permissions.stream()
                        .sorted()
                        .toList();
            });
        });
    }

    public List<ComponentResponse> genreComponents() {
        return graphAccessGuard.read(this::genreComponentsInternal);
    }

    public List<ComponentResponse> genreConnectedComponents() {
        return genreComponents();
    }

    public List<ComponentResponse> connectedComponentsByGenre() {
        return genreComponents();
    }

    private List<ComponentResponse> genreComponentsInternal() {
        JanusGraph graph = graphProvider.get();
        TinkerGraph computationGraph = TinkerGraph.open();
        Set<String> noGenreEventIds = new HashSet<>();

        try {
            inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                Map<String, Vertex> copiedVertices = new HashMap<>();
                Set<String> eventStableIds = new HashSet<>();
                Set<String> eventsWithGenre = new HashSet<>();

                List<Vertex> sourceVertices = g.V().toList();
                long genreVertexCount = sourceVertices.stream()
                        .filter(vertex -> "Event".equals(vertex.label())
                                || "Genre".equals(vertex.label()))
                        .count();

                if (genreVertexCount > maxComponentVertices) {
                    throw new ResponseStatusException(
                            HttpStatus.PAYLOAD_TOO_LARGE,
                            "Genre subgraph has " + genreVertexCount
                                    + " vertices; in-memory GraphComputer limit is "
                                    + maxComponentVertices
                    );
                }

                for (Vertex source : sourceVertices) {
                    if (!"Event".equals(source.label())
                            && !"Genre".equals(source.label())) {
                        continue;
                    }

                    Vertex target = computationGraph.addVertex(
                            T.label,
                            source.label()
                    );

                    source.properties().forEachRemaining(property ->
                            target.property(property.key(), property.value())
                    );

                    String stableId = stringProperty(source, "stableId");

                    if (stableId != null) {
                        copiedVertices.put(stableId, target);
                        if ("Event".equals(source.label())) {
                            eventStableIds.add(stableId);
                        }
                    }
                }

                for (Edge source : g.E().hasLabel("HAS_GENRE").toList()) {
                    String fromId = stringProperty(
                            source.outVertex(),
                            "stableId"
                    );

                    String toId = stringProperty(
                            source.inVertex(),
                            "stableId"
                    );

                    Vertex from = copiedVertices.get(fromId);
                    Vertex to = copiedVertices.get(toId);

                    if (from == null || to == null) {
                        continue;
                    }

                    if (fromId != null) {
                        eventsWithGenre.add(fromId);
                    }

                    Edge target = from.addEdge(source.label(), to);

                    source.properties().forEachRemaining(property ->
                            target.property(property.key(), property.value())
                    );
                }

                for (String eventId : eventStableIds) {
                    if (!eventsWithGenre.contains(eventId)) {
                        noGenreEventIds.add(eventId);
                    }
                }

                return null;
            });

            List<ComponentResponse> computed = connectedComponentsOf(computationGraph);

            if (noGenreEventIds.isEmpty()) {
                return computed;
            }

            List<ComponentResponse> result = new ArrayList<>();
            for (ComponentResponse component : computed) {
                boolean onlyNoGenreEvents = !component.vertices().isEmpty()
                        && component.vertices().stream()
                        .allMatch(noGenreEventIds::contains);
                if (!onlyNoGenreEvents) {
                    result.add(component);
                }
            }

            List<String> sortedNoGenreEvents = noGenreEventIds.stream()
                    .sorted()
                    .toList();
            result.add(new ComponentResponse(
                    "no-genre",
                    sortedNoGenreEvents,
                    sortedNoGenreEvents.size()
            ));
            return result;
        } finally {
            computationGraph.close();
        }
    }

    public List<RecommendationResponse> recommendations(String userId) {
        return graphAccessGuard.read(() -> {
            JanusGraph graph = graphProvider.get();

            UserInterests interests = inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                String userStableId = "user:" + userId;

                boolean userExists = g.V().has("stableId", userStableId).hasNext();
                if (!userExists) {
                    throw new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "User not found in graph. Synchronize graph first."
                    );
                }

                Set<String> viewedEventIds = new LinkedHashSet<>();
                Set<String> topViewedGenreNames = new LinkedHashSet<>();
                String topViewedEventId = null;
                int topViewCount = -1;
                String topLastViewedAt = "";

                List<Edge> interestEdges = g.V()
                        .has("stableId", userStableId)
                        .outE("INTERESTED_IN")
                        .toList();

                for (Edge interestEdge : interestEdges) {
                    Vertex viewed = interestEdge.inVertex();
                    if (!"Event".equals(viewed.label())) {
                        continue;
                    }

                    String stableId = stringProperty(viewed, "stableId");
                    if (stableId == null) {
                        continue;
                    }

                    viewedEventIds.add(stableId);

                    int viewCount = intProperty(interestEdge, "viewCount", 1);
                    String lastViewedAt = stringProperty(interestEdge, "lastViewedAt");
                    if (lastViewedAt == null) {
                        lastViewedAt = "";
                    }

                    boolean moreViewed = viewCount > topViewCount;
                    boolean sameViewsMoreRecent = viewCount == topViewCount
                            && lastViewedAt.compareTo(topLastViewedAt) > 0;
                    boolean sameViewsSameTimeEarlierId = viewCount == topViewCount
                            && lastViewedAt.equals(topLastViewedAt)
                            && (topViewedEventId == null
                            || stableId.compareTo(topViewedEventId) < 0);

                    if (moreViewed || sameViewsMoreRecent || sameViewsSameTimeEarlierId) {
                        topViewedEventId = stableId;
                        topViewCount = viewCount;
                        topLastViewedAt = lastViewedAt;
                    }
                }

                if (topViewedEventId == null) {
                    return new UserInterests(
                            viewedEventIds,
                            null,
                            topViewedGenreNames
                    );
                }

                Vertex topViewedVertex = g.V()
                        .has("stableId", topViewedEventId)
                        .tryNext()
                        .orElse(null);

                if (topViewedVertex != null) {
                    g.V(topViewedVertex.id())
                            .out("HAS_GENRE")
                            .<String>values("genreName")
                            .forEachRemaining(topViewedGenreNames::add);
                }

                return new UserInterests(
                        viewedEventIds,
                        topViewedEventId,
                        topViewedGenreNames
                );
            });

            if (interests.viewedEventIds().isEmpty()
                    || interests.topViewedEventId() == null) {
                return List.<RecommendationResponse>of();
            }

            List<ComponentResponse> components = genreComponentsInternal();
            Map<String, String> componentByVertex = new HashMap<>();

            for (ComponentResponse component : components) {
                for (String vertex : component.vertices()) {
                    componentByVertex.put(vertex, component.componentId());
                }
            }

            Set<String> viewedComponents = new HashSet<>();
            String topComponentId = componentByVertex.get(interests.topViewedEventId());
            if (topComponentId != null) {
                viewedComponents.add(topComponentId);
            }

            if (viewedComponents.isEmpty()) {
                return List.<RecommendationResponse>of();
            }

            List<RecommendationResponse> recommendations = inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                List<RecommendationResponse> result = new ArrayList<>();

                for (Vertex candidate : g.V().hasLabel("Event").toList()) {
                    String candidateId = stringProperty(candidate, "stableId");
                    if (candidateId == null
                            || interests.viewedEventIds().contains(candidateId)) {
                        continue;
                    }

                    String componentId = componentByVertex.get(candidateId);
                    if (componentId == null
                            || !viewedComponents.contains(componentId)) {
                        continue;
                    }

                    List<String> allGenres = g.V(candidate.id())
                            .out("HAS_GENRE")
                            .<String>values("genreName")
                            .dedup()
                            .toList()
                            .stream()
                            .filter(genre -> genre != null && !genre.isBlank())
                            .distinct()
                            .sorted()
                            .toList();

                    List<String> matchedGenres = allGenres.stream()
                            .filter(interests.topViewedGenreNames()::contains)
                            .toList();

                    int score = Math.max(1, matchedGenres.size());

                    result.add(new RecommendationResponse(
                            candidateId,
                            stringProperty(candidate, "title"),
                            stringProperty(candidate, "author"),
                            stringProperty(candidate, "category"),
                            stringProperty(candidate, "sourceId"),
                            score,
                            matchedGenres,
                            allGenres
                    ));
                }

                return result;
            });

            return recommendations.stream()
                    .sorted(Comparator
                            .comparingInt(RecommendationResponse::score)
                            .reversed()
                            .thenComparing(recommendation ->
                                    recommendation.stableId() == null
                                            ? ""
                                            : recommendation.stableId()
                            ))
                    .limit(10)
                    .toList();
        });
    }

    public List<ComponentResponse> connectedComponents() {
        return graphAccessGuard.read(this::connectedComponentsInternal);
    }

    private List<ComponentResponse> connectedComponentsInternal() {
        JanusGraph graph = graphProvider.get();
        TinkerGraph computationGraph = TinkerGraph.open();

        try {
            inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                Map<String, Vertex> copiedVertices = new HashMap<>();

                List<Vertex> sourceVertices = g.V().toList();

                long domainVertexCount = sourceVertices.stream()
                        .filter(vertex -> !"BenchmarkNode".equals(vertex.label()))
                        .count();

                if (domainVertexCount > maxComponentVertices) {
                    throw new ResponseStatusException(
                            HttpStatus.PAYLOAD_TOO_LARGE,
                            "Graph has " + domainVertexCount
                                    + " vertices; in-memory GraphComputer limit is "
                                    + maxComponentVertices
                    );
                }

                for (Vertex source : sourceVertices) {
                    if ("BenchmarkNode".equals(source.label())) {
                        continue;
                    }

                    Vertex target = computationGraph.addVertex(
                            T.label,
                            source.label()
                    );

                    source.properties().forEachRemaining(property ->
                            target.property(property.key(), property.value())
                    );

                    String stableId = stringProperty(source, "stableId");

                    if (stableId != null) {
                        copiedVertices.put(stableId, target);
                    }
                }

                List<Edge> sourceEdges = g.E().toList();

                for (Edge source : sourceEdges) {
                    if ("BENCHMARK_LINK".equals(source.label())) {
                        continue;
                    }

                    String fromId = stringProperty(
                            source.outVertex(),
                            "stableId"
                    );

                    String toId = stringProperty(
                            source.inVertex(),
                            "stableId"
                    );

                    Vertex from = copiedVertices.get(fromId);
                    Vertex to = copiedVertices.get(toId);

                    if (from == null || to == null) {
                        continue;
                    }

                    Edge target = from.addEdge(source.label(), to);

                    source.properties().forEachRemaining(property ->
                            target.property(property.key(), property.value())
                    );
                }

                return null;
            });

            return connectedComponentsOf(computationGraph);

        } finally {
            computationGraph.close();
        }
    }

    private List<ComponentResponse> connectedComponentsOf(TinkerGraph computationGraph) {
        GraphTraversalSource computer =
                computationGraph.traversal().withComputer();

        List<Map<String, Object>> rows = computer.V()
                .connectedComponent()
                .with(
                        ConnectedComponent.propertyName,
                        "component"
                )
                .project("stableId", "component")
                .by("stableId")
                .by("component")
                .toList();

        Map<String, List<String>> groups = new TreeMap<>();

        for (Map<String, Object> row : rows) {
            String componentId = String.valueOf(
                    row.get("component")
            );

            String stableId = String.valueOf(
                    row.get("stableId")
            );

            groups.computeIfAbsent(
                    componentId,
                    key -> new ArrayList<>()
            ).add(stableId);
        }

        return groups.entrySet().stream()
                .map(entry -> new ComponentResponse(
                        entry.getKey(),
                        entry.getValue().stream().sorted().toList(),
                        entry.getValue().size()
                ))
                .toList();
    }

    public Map<String, Object> profile(String stableId) {
        return graphAccessGuard.read(() -> {
            JanusGraph graph = graphProvider.get();

            return inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();

            Vertex start = g.V()
                    .has("stableId", stableId)
                    .tryNext()
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Vertex not found: " + stableId
                    ));

            TraversalMetrics metrics = g.V(start.id())
                    .both()
                    .fold()
                    .profile()
                    .next();

            Map<String, Object> result = new LinkedHashMap<>();
            String safeStableId = stableId.replace("'", "\\'");

            result.put("vertexId", stableId);
            result.put(
                    "query",
                    "g.V().has('stableId', '" + safeStableId + "').both().fold().profile()"
            );
                result.put("index", "byStableId");
                result.put(
                        "durationMs",
                        metrics.getDuration(TimeUnit.NANOSECONDS) / 1_000_000.0
                );
                result.put("metrics", metrics.toString());
                result.put(
                        "steps",
                        metrics.getMetrics().stream()
                                .map(this::profileStep)
                                .toList()
                );
                return result;
            });
        });
    }

    private Map<String, Object> profileStep(Metrics metrics) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("name", metrics.getName());
        step.put("durationMs", metrics.getDuration(TimeUnit.NANOSECONDS) / 1_000_000.0);
        step.put("counts", new LinkedHashMap<>(metrics.getCounts()));

        Map<String, Object> annotations = new LinkedHashMap<>();
        metrics.getAnnotations().forEach((key, value) ->
                annotations.put(key, value == null ? null : String.valueOf(value))
        );
        step.put("annotations", annotations);

        List<Map<String, Object>> nested = metrics.getNested().stream()
                .map(this::profileStep)
                .toList();
        if (!nested.isEmpty()) {
            step.put("nested", nested);
        }
        return step;
    }

    public BenchmarkResponse benchmarkDeep(
            int vertices,
            int depth,
            int runs,
            int warmup
    ) {
        JanusGraph graph = graphProvider.get();
        int safeVertices = Math.max(2, Math.min(20000, vertices));
        int safeDepth = Math.max(1, Math.min(10000, depth));
        int safeRuns = Math.max(1, Math.min(100, runs));
        int safeWarmup = Math.max(0, Math.min(50, warmup));

        String runId = UUID.randomUUID().toString();
        Object startVertexId;
        boolean committed = false;
        int processedVertexCount = 0;
        int processedEdgeCount = 0;

        try {
            List<Vertex> nodes = new ArrayList<>();

            for (int i = 0; i < safeVertices; i++) {
                Vertex vertex = graph.addVertex(
                        T.label,
                        "BenchmarkNode",
                        "stableId",
                        "benchmark:" + runId + ":" + i,
                        "benchmarkRunId",
                        runId
                );

                nodes.add(vertex);
            }

            for (int i = 0; i < safeVertices - 1; i++) {
                Edge edge = nodes.get(i).addEdge(
                        "BENCHMARK_LINK",
                        nodes.get(i + 1)
                );

                edge.property(
                        "stableId",
                        "benchmark-edge:" + runId + ":" + i
                );
            }

            startVertexId = nodes.get(0).id();
            graph.tx().commit();
            committed = true;

            for (int i = 0; i < safeWarmup; i++) {
                runDeepTraversal(graph, startVertexId, safeDepth);
            }

            double[] runTimesMs = new double[safeRuns];

            for (int i = 0; i < safeRuns; i++) {
                TraversalRun run = runDeepTraversal(graph, startVertexId, safeDepth);
                runTimesMs[i] = run.elapsedNanos() / 1_000_000.0;
                processedVertexCount = run.processedVertices();
                processedEdgeCount = run.processedEdges();
            }

            double[] sorted = Arrays.copyOf(runTimesMs, runTimesMs.length);
            Arrays.sort(sorted);

            double minMs = sorted[0];
            double maxMs = sorted[sorted.length - 1];
            double medianMs = percentile(sorted, 0.5);
            double p95Ms = percentile(sorted, 0.95);
            double meanMs = Arrays.stream(sorted).average().orElse(0.0);

            return new BenchmarkResponse(
                    safeVertices,
                    safeVertices - 1,
                    safeDepth,
                    safeWarmup,
                    safeRuns,
                    processedVertexCount,
                    processedEdgeCount,
                    medianMs,
                    minMs,
                    medianMs,
                    meanMs,
                    p95Ms,
                    maxMs,
                    medianMs == 0
                            ? 0
                            : processedVertexCount * 1000.0 / medianMs
            );

        } catch (Exception exception) {
            rollbackQuietly(graph);
            throw new IllegalStateException(
                    "Deep traversal benchmark failed",
                    exception
            );
        } finally {
            if (committed) {
                try {
                    graph.traversal()
                            .V()
                            .has("benchmarkRunId", runId)
                            .drop()
                            .iterate();

                    graph.tx().commit();

                } catch (Exception cleanupException) {
                    rollbackQuietly(graph);
                }
            }
        }
    }

    /**
     * Runs several traversal depths on one temporary sparse chain so that graph setup/cleanup
     * does not introduce extra noise between points and is measured separately.
     */
    public BenchmarkSuiteResponse benchmarkDeepSuite(
            int vertices,
            List<Integer> depths,
            int runs,
            int warmup
    ) {
        JanusGraph graph = graphProvider.get();
        int safeVertices = Math.max(2, Math.min(20000, vertices));
        int safeRuns = Math.max(1, Math.min(100, runs));
        int safeWarmup = Math.max(0, Math.min(50, warmup));
        List<Integer> safeDepths = depths == null
                ? List.of()
                : depths.stream()
                        .filter(depth -> depth != null)
                        .map(depth -> Math.max(1, Math.min(10000, depth)))
                        .distinct()
                        .sorted()
                        .toList();

        if (safeDepths.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Depths must not be empty"
            );
        }

        String runId = UUID.randomUUID().toString();
        boolean committed = false;
        double setupMs = 0.0;
        double cleanupMs = 0.0;

        try {
            long setupStarted = System.nanoTime();
            List<Vertex> nodes = new ArrayList<>();

            for (int i = 0; i < safeVertices; i++) {
                nodes.add(graph.addVertex(
                        T.label,
                        "BenchmarkNode",
                        "stableId",
                        "benchmark:" + runId + ":" + i,
                        "benchmarkRunId",
                        runId
                ));
            }

            for (int i = 0; i < safeVertices - 1; i++) {
                Edge edge = nodes.get(i).addEdge("BENCHMARK_LINK", nodes.get(i + 1));
                edge.property("stableId", "benchmark-edge:" + runId + ":" + i);
            }

            Object startVertexId = nodes.get(0).id();
            graph.tx().commit();
            committed = true;
            setupMs = (System.nanoTime() - setupStarted) / 1_000_000.0;

            List<BenchmarkPoint> points = new ArrayList<>();

            for (int depth : safeDepths) {
                for (int i = 0; i < safeWarmup; i++) {
                    runDeepTraversal(graph, startVertexId, depth);
                }

                double[] runTimesMs = new double[safeRuns];
                int processedVertexCount = 0;
                int processedEdgeCount = 0;

                for (int i = 0; i < safeRuns; i++) {
                    TraversalRun run = runDeepTraversal(graph, startVertexId, depth);
                    runTimesMs[i] = run.elapsedNanos() / 1_000_000.0;
                    processedVertexCount = run.processedVertices();
                    processedEdgeCount = run.processedEdges();
                }

                double[] sorted = Arrays.copyOf(runTimesMs, runTimesMs.length);
                Arrays.sort(sorted);

                double minMs = sorted[0];
                double maxMs = sorted[sorted.length - 1];
                double medianMs = percentile(sorted, 0.5);
                double p95Ms = percentile(sorted, 0.95);
                double meanMs = Arrays.stream(sorted).average().orElse(0.0);

                points.add(new BenchmarkPoint(
                        depth,
                        processedVertexCount,
                        processedEdgeCount,
                        minMs,
                        medianMs,
                        meanMs,
                        p95Ms,
                        maxMs,
                        medianMs == 0
                                ? 0
                                : processedVertexCount * 1000.0 / medianMs
                ));
            }

            long cleanupStarted = System.nanoTime();
            graph.traversal()
                    .V()
                    .has("benchmarkRunId", runId)
                    .drop()
                    .iterate();
            graph.tx().commit();
            committed = false;
            cleanupMs = (System.nanoTime() - cleanupStarted) / 1_000_000.0;

            return new BenchmarkSuiteResponse(
                    safeVertices,
                    safeVertices - 1,
                    safeWarmup,
                    safeRuns,
                    setupMs,
                    cleanupMs,
                    points
            );
        } catch (Exception exception) {
            rollbackQuietly(graph);
            throw new IllegalStateException(
                    "Deep traversal benchmark suite failed",
                    exception
            );
        } finally {
            if (committed) {
                try {
                    graph.traversal()
                            .V()
                            .has("benchmarkRunId", runId)
                            .drop()
                            .iterate();
                    graph.tx().commit();
                } catch (Exception cleanupException) {
                    rollbackQuietly(graph);
                }
            }
        }
    }

    private TraversalRun runDeepTraversal(
            JanusGraph graph,
            Object startVertexId,
            int depth
    ) {
        long[] processed = {1L, 0L}; // [vertices, edges]

        long started = System.nanoTime();

        graph.traversal()
                .V(startVertexId)
                .repeat(
                        outE("BENCHMARK_LINK")
                                .sideEffect(traverser -> {
                                    processed[1]++;
                                })
                                .inV()
                                .sideEffect(traverser -> {
                                    processed[0]++;
                                })
                )
                .emit()
                .times(depth)
                .iterate();

        long elapsedNanos = System.nanoTime() - started;
        graph.tx().commit();

        return new TraversalRun(
                elapsedNanos,
                (int) processed[0],
                (int) processed[1]
        );
    }

    private double percentile(double[] sorted, double quantile) {
        if (sorted.length == 1) {
            return sorted[0];
        }
        double position = quantile * (sorted.length - 1);
        int lower = (int) Math.floor(position);
        int upper = (int) Math.ceil(position);
        if (lower == upper) {
            return sorted[lower];
        }
        double fraction = position - lower;
        return sorted[lower] + (sorted[upper] - sorted[lower]) * fraction;
    }

    public Map<String, Object> statistics() {
        return graphAccessGuard.read(() -> {
            JanusGraph graph = graphProvider.get();

            return inTransaction(graph, () -> {
                GraphTraversalSource g = graph.traversal();
                long vertices = g.V().count().next();
                long edges = g.E().count().next();
                long domainVertices = g.V()
                        .not(org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
                                .hasLabel("BenchmarkNode"))
                        .count()
                        .next();
                long domainEdges = g.E()
                        .not(org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
                                .hasLabel("BENCHMARK_LINK"))
                        .count()
                        .next();

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("vertices", vertices);
                result.put("edges", edges);
                result.put("domainVertices", domainVertices);
                result.put("domainEdges", domainEdges);
                result.put("benchmarkVertices", vertices - domainVertices);
                result.put("benchmarkEdges", edges - domainEdges);
                result.put("backend", "ScyllaDB");
                result.put("database", "JanusGraph");
                return result;
            });
        });
    }

    private <T> T inTransaction(JanusGraph graph, Supplier<T> action) {
        try {
            T result = action.get();
            graph.tx().commit();
            return result;
        } catch (RuntimeException | Error exception) {
            rollbackQuietly(graph);
            throw exception;
        }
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

    private String stringProperty(
            Vertex vertex,
            String propertyName
    ) {
        var iterator = vertex.properties(propertyName);

        if (!iterator.hasNext()) {
            return null;
        }

        Object value = iterator.next().value();
        return value == null ? null : String.valueOf(value);
    }

    private String stringProperty(
            Edge edge,
            String propertyName
    ) {
        var iterator = edge.properties(propertyName);

        if (!iterator.hasNext()) {
            return null;
        }

        Object value = iterator.next().value();
        return value == null ? null : String.valueOf(value);
    }

    private int intProperty(
            Edge edge,
            String propertyName,
            int fallback
    ) {
        var iterator = edge.properties(propertyName);

        if (!iterator.hasNext()) {
            return fallback;
        }

        Object value = iterator.next().value();
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    public record NeighborResponse(
            String stableId,
            String label,
            String name,
            String title,
            String code,
            int depth
    ) {
    }

    public record RecommendationResponse(
            String stableId,
            String title,
            String author,
            String category,
            String sourceId,
            int score,
            List<String> matchedGenres,
            List<String> genres
    ) {
    }

    public record ComponentResponse(
            String componentId,
            List<String> vertices,
            int size
    ) {
    }

    private record UserInterests(
            Set<String> viewedEventIds,
            String topViewedEventId,
            Set<String> topViewedGenreNames
    ) {
    }

    public record BenchmarkResponse(
            int createdVertices,
            int createdEdges,
            int requestedDepth,
            int warmupRuns,
            int measuredRuns,
            int processedVertices,
            int processedEdges,
            double elapsedMs,
            double minMs,
            double medianMs,
            double meanMs,
            double p95Ms,
            double maxMs,
            double verticesPerSecond
    ) {
    }

    public record BenchmarkPoint(
            int depth,
            int processedVertices,
            int processedEdges,
            double minMs,
            double medianMs,
            double meanMs,
            double p95Ms,
            double maxMs,
            double verticesPerSecond
    ) {
    }

    public record BenchmarkSuiteResponse(
            int createdVertices,
            int createdEdges,
            int warmupRuns,
            int measuredRuns,
            double setupMs,
            double cleanupMs,
            List<BenchmarkPoint> results
    ) {
    }

    private record TraversalRun(
            long elapsedNanos,
            int processedVertices,
            int processedEdges
    ) {
    }
}
