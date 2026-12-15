package ru.library.event.service;

import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ConnectedComponent;
import org.apache.tinkerpop.gremlin.process.traversal.Path;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalMetrics;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.janusgraph.core.JanusGraph;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.both;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.inV;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.out;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.outE;

@Service
public class GraphQueryService {

    private final JanusGraph graph;

    public GraphQueryService(JanusGraph graph) {
        this.graph = graph;
    }

    public List<NeighborResponse> neighbors(
            String stableId,
            int depth
    ) {
        if (depth != 1 && depth != 2) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Depth must be 1 or 2"
            );
        }

        Vertex start = graph.traversal()
                .V()
                .has("stableId", stableId)
                .tryNext()
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Vertex not found: " + stableId
                ));

        List<Path> paths = graph.traversal()
                .V(start.id())
                .repeat(both().simplePath())
                .emit()
                .times(depth)
                .path()
                .toList();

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
    }

    public List<String> effectivePermissions(String userId) {
        String userStableId = "user:" + userId;

        List<Vertex> directRoles = graph.traversal()
                .V()
                .has("stableId", userStableId)
                .out("HAS_ROLE")
                .toList();

        if (directRoles.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "User not found in graph. Synchronize graph first."
            );
        }

        Set<String> allRoleIds = new LinkedHashSet<>();

        for (Vertex directRole : directRoles) {
            String directRoleId = stringProperty(directRole, "stableId");

            if (directRoleId != null) {
                allRoleIds.add(directRoleId);
            }

            List<Vertex> inheritedRoles = graph.traversal()
                    .V(directRole.id())
                    .repeat(out("INHERITS_ROLE").simplePath())
                    .emit()
                    .times(10)
                    .toList();

            for (Vertex inherited : inheritedRoles) {
                String inheritedRoleId =
                        stringProperty(inherited, "stableId");

                if (inheritedRoleId != null) {
                    allRoleIds.add(inheritedRoleId);
                }
            }
        }

        Set<String> permissions = new LinkedHashSet<>();

        for (String roleId : allRoleIds) {
            List<String> rolePermissions = graph.traversal()
                    .V()
                    .has("stableId", roleId)
                    .out("GRANTS_PERMISSION")
                    .<String>values("code")
                    .toList();

            permissions.addAll(rolePermissions);
        }

        return permissions.stream()
                .sorted()
                .toList();
    }

    public List<ComponentResponse> connectedComponents() {
        TinkerGraph computationGraph = TinkerGraph.open();

        try {
            Map<String, Vertex> copiedVertices = new HashMap<>();

            List<Vertex> sourceVertices = graph.traversal()
                    .V()
                    .toList();

            List<Edge> sourceEdges = graph.traversal()
                    .E()
                    .toList();

            for (Vertex source : sourceVertices) {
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

            for (Edge source : sourceEdges) {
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

        } finally {
            computationGraph.close();
        }
    }

    public Map<String, Object> profile(String stableId) {
        TraversalMetrics metrics = graph.traversal()
                .V()
                .has("stableId", stableId)
                .both()
                .profile()
                .next();

        Map<String, Object> result = new LinkedHashMap<>();

        result.put(
                "query",
                "g.V().has('stableId', '" + stableId + "').both().profile()"
        );

        result.put("index", "byStableId");
        result.put("metrics", metrics.toString());

        return result;
    }

    public BenchmarkResponse benchmarkDeep(
            int vertices,
            int depth
    ) {
        int safeVertices = Math.max(2, Math.min(5000, vertices));
        int safeDepth = Math.max(1, Math.min(1000, depth));

        String runId = UUID.randomUUID().toString();

        List<Vertex> nodes = new ArrayList<>();

        boolean committed = false;

        try {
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

            graph.tx().commit();
            committed = true;

            long started = System.nanoTime();

            List<Path> paths = graph.traversal()
                    .V(nodes.get(0).id())
                    .repeat(outE("BENCHMARK_LINK").inV())
                    .emit()
                    .times(safeDepth)
                    .path()
                    .toList();

            long elapsedNanos = System.nanoTime() - started;

            Set<String> processedVertexIds = new HashSet<>();
            Set<Object> processedEdgeIds = new HashSet<>();

            for (Path path : paths) {
                for (Object element : path.objects()) {
                    if (element instanceof Vertex vertex) {
                        String vertexId =
                                stringProperty(vertex, "stableId");

                        if (vertexId != null) {
                            processedVertexIds.add(vertexId);
                        }

                    } else if (element instanceof Edge edge) {
                        processedEdgeIds.add(edge.id());
                    }
                }
            }

            double elapsedMs = elapsedNanos / 1_000_000.0;

            return new BenchmarkResponse(
                    safeVertices,
                    safeVertices - 1,
                    safeDepth,
                    processedVertexIds.size(),
                    processedEdgeIds.size(),
                    elapsedMs,
                    elapsedMs == 0
                            ? 0
                            : processedVertexIds.size() * 1000.0 / elapsedMs
            );

        } catch (Exception exception) {
            if (!committed) {
                graph.tx().rollback();
            }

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
                    graph.tx().rollback();
                }
            }
        }
    }

    public Map<String, Object> statistics() {
        Map<String, Object> result = new LinkedHashMap<>();

        result.put(
                "vertices",
                graph.traversal().V().count().next()
        );

        result.put(
                "edges",
                graph.traversal().E().count().next()
        );

        result.put("backend", "ScyllaDB");
        result.put("database", "JanusGraph");

        return result;
    }

    private String stringProperty(
            Vertex vertex,
            String propertyName
    ) {
        var iterator = vertex.properties(propertyName);

        if (!iterator.hasNext()) {
            return null;
        }

        return String.valueOf(iterator.next().value());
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

    public record ComponentResponse(
            String componentId,
            List<String> vertices,
            int size
    ) {
    }

    public record BenchmarkResponse(
            int createdVertices,
            int createdEdges,
            int requestedDepth,
            int processedVertices,
            int processedEdges,
            double elapsedMs,
            double verticesPerSecond
    ) {
    }
}