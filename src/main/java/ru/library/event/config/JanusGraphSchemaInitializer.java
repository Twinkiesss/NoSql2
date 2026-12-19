package ru.library.event.config;

import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.Cardinality;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.Multiplicity;
import org.janusgraph.core.PropertyKey;
import org.janusgraph.core.schema.JanusGraphIndex;
import org.janusgraph.core.schema.JanusGraphManagement;
import org.janusgraph.core.schema.SchemaAction;
import org.janusgraph.core.schema.SchemaStatus;
import org.janusgraph.graphdb.database.management.ManagementSystem;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class JanusGraphSchemaInitializer {

    private static final List<String> INDEX_NAMES = List.of(
            "byStableId",
            "byEdgeStableId",
            "byBenchmarkRunId",
            "byGenreName"
    );

    public synchronized void initializeSchema(JanusGraph graph) {
        JanusGraphManagement management = graph.openManagement();

        try {
            createProperty(management, "stableId", String.class);
            createProperty(management, "sourceId", String.class);
            createProperty(management, "name", String.class);
            createProperty(management, "code", String.class);
            createProperty(management, "roleName", String.class);
            createProperty(management, "title", String.class);
            createProperty(management, "author", String.class);
            createProperty(management, "category", String.class);
            createProperty(management, "genreName", String.class);
            createProperty(management, "createdAt", String.class);
            createProperty(management, "availableCopies", Integer.class);
            createProperty(management, "viewCount", Integer.class);
            createProperty(management, "lastViewedAt", String.class);
            createProperty(management, "schemaVersion", Integer.class);
            createProperty(management, "benchmarkRunId", String.class);

            createVertexLabel(management, "User");
            createVertexLabel(management, "Role");
            createVertexLabel(management, "Permission");
            createVertexLabel(management, "Event");
            createVertexLabel(management, "Genre");
            createVertexLabel(management, "BenchmarkNode");

            createEdgeLabel(management, "HAS_ROLE");
            createEdgeLabel(management, "INHERITS_ROLE");
            createEdgeLabel(management, "GRANTS_PERMISSION");
            createEdgeLabel(management, "CREATED_EVENT");
            createEdgeLabel(management, "HAS_GENRE");
            createEdgeLabel(management, "INTERESTED_IN");
            createEdgeLabel(management, "BENCHMARK_LINK");

            PropertyKey stableId = management.getPropertyKey("stableId");

            if (management.getGraphIndex("byStableId") == null) {
                management.buildIndex("byStableId", Vertex.class)
                        .addKey(stableId)
                        .unique()
                        .buildCompositeIndex();
            }

            if (management.getGraphIndex("byEdgeStableId") == null) {
                // JanusGraph allows unique indexes only on vertices; edge stableId
                // duplicates are prevented by GraphProjectionService during sync.
                management.buildIndex("byEdgeStableId", Edge.class)
                        .addKey(stableId)
                        .buildCompositeIndex();
            }

            if (management.getGraphIndex("byBenchmarkRunId") == null) {
                PropertyKey benchmarkRunId = management.getPropertyKey("benchmarkRunId");

                management.buildIndex("byBenchmarkRunId", Vertex.class)
                        .addKey(benchmarkRunId)
                        .buildCompositeIndex();
            }

            if (management.getGraphIndex("byGenreName") == null) {
                PropertyKey genreName = management.getPropertyKey("genreName");

                management.buildIndex("byGenreName", Vertex.class)
                        .addKey(genreName)
                        .buildCompositeIndex();
            }

            management.commit();

        } catch (Exception exception) {
            if (management.isOpen()) {
                management.rollback();
            }

            throw new IllegalStateException(
                    "Cannot initialize JanusGraph schema",
                    exception
            );
        }

        // On every startup verify that all schema indexes are enabled. This recovers
        // from crashes that happened after index creation but before REINDEX/ENABLED.
        for (String indexName : INDEX_NAMES) {
            ensureIndexEnabled(graph, indexName);
        }
    }

    private void ensureIndexEnabled(JanusGraph graph, String indexName) {
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                SchemaStatus status = indexStatus(graph, indexName);
                if (status == null || status == SchemaStatus.ENABLED) {
                    return;
                }

                if (status == SchemaStatus.INSTALLED) {
                    updateIndex(graph, indexName, SchemaAction.REGISTER_INDEX);
                    ManagementSystem.awaitGraphIndexStatus(graph, indexName)
                            .status(SchemaStatus.REGISTERED)
                            .call();
                    continue;
                }

                if (status == SchemaStatus.REGISTERED) {
                    updateIndex(graph, indexName, SchemaAction.REINDEX);
                    ManagementSystem.awaitGraphIndexStatus(graph, indexName)
                            .status(SchemaStatus.ENABLED)
                            .call();
                    continue;
                }

                ManagementSystem.awaitGraphIndexStatus(graph, indexName)
                        .status(SchemaStatus.ENABLED)
                        .call();
            }

            if (!isIndexEnabled(graph, indexName)) {
                throw new IllegalStateException(
                        "Index did not reach ENABLED status: " + indexName
                );
            }
        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Cannot enable JanusGraph index " + indexName,
                    exception
            );
        }
    }

    private void updateIndex(
            JanusGraph graph,
            String indexName,
            SchemaAction action
    ) {
        JanusGraphManagement management = graph.openManagement();
        try {
            JanusGraphIndex index = management.getGraphIndex(indexName);
            if (index == null) {
                management.rollback();
                return;
            }
            management.updateIndex(index, action).get();
            management.commit();
        } catch (Exception exception) {
            if (management.isOpen()) {
                management.rollback();
            }
            throw new IllegalStateException(
                    "Cannot update JanusGraph index " + indexName + " with " + action,
                    exception
            );
        }
    }

    private SchemaStatus indexStatus(JanusGraph graph, String indexName) {
        JanusGraphManagement management = graph.openManagement();
        try {
            JanusGraphIndex index = management.getGraphIndex(indexName);
            if (index == null) {
                return null;
            }
            SchemaStatus result = SchemaStatus.ENABLED;
            for (PropertyKey key : index.getFieldKeys()) {
                SchemaStatus status = index.getIndexStatus(key);
                if (status != SchemaStatus.ENABLED) {
                    result = status;
                    break;
                }
            }
            return result;
        } finally {
            if (management.isOpen()) {
                management.rollback();
            }
        }
    }

    private boolean isIndexEnabled(JanusGraph graph, String indexName) {
        JanusGraphManagement management = graph.openManagement();
        try {
            JanusGraphIndex index = management.getGraphIndex(indexName);
            if (index == null) {
                return false;
            }
            for (PropertyKey key : index.getFieldKeys()) {
                if (index.getIndexStatus(key) != SchemaStatus.ENABLED) {
                    return false;
                }
            }
            return true;
        } finally {
            if (management.isOpen()) {
                management.rollback();
            }
        }
    }

    private void createProperty(
            JanusGraphManagement management,
            String name,
            Class<?> type
    ) {
        if (management.getPropertyKey(name) == null) {
            management.makePropertyKey(name)
                    .dataType(type)
                    .cardinality(Cardinality.SINGLE)
                    .make();
        }
    }

    private void createVertexLabel(
            JanusGraphManagement management,
            String name
    ) {
        if (!management.containsVertexLabel(name)) {
            management.makeVertexLabel(name).make();
        }
    }

    private void createEdgeLabel(
            JanusGraphManagement management,
            String name
    ) {
        if (!management.containsEdgeLabel(name)) {
            management.makeEdgeLabel(name)
                    .multiplicity(Multiplicity.SIMPLE)
                    .make();
        }
    }
}
