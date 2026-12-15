package ru.library.event.config;

import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.Multiplicity;
import org.janusgraph.core.PropertyKey;
import org.janusgraph.core.schema.JanusGraphIndex;
import org.janusgraph.core.schema.JanusGraphManagement;
import org.janusgraph.core.schema.SchemaAction;
import org.janusgraph.core.schema.SchemaStatus;
import org.janusgraph.graphdb.database.management.ManagementSystem;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class JanusGraphSchemaInitializer implements ApplicationRunner {

    private final JanusGraph graph;

    public JanusGraphSchemaInitializer(JanusGraph graph) {
        this.graph = graph;
    }

    @Override
    public void run(ApplicationArguments args) {
        initializeSchema();
    }

    public synchronized void initializeSchema() {
        boolean indexCreated = false;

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
            createProperty(management, "createdAt", String.class);
            createProperty(management, "availableCopies", Integer.class);
            createProperty(management, "schemaVersion", Integer.class);
            createProperty(management, "benchmarkRunId", String.class);

            createVertexLabel(management, "User");
            createVertexLabel(management, "Role");
            createVertexLabel(management, "Permission");
            createVertexLabel(management, "Event");
            createVertexLabel(management, "BenchmarkNode");

            createEdgeLabel(management, "HAS_ROLE");
            createEdgeLabel(management, "INHERITS_ROLE");
            createEdgeLabel(management, "GRANTS_PERMISSION");
            createEdgeLabel(management, "CREATED_EVENT");
            createEdgeLabel(management, "BENCHMARK_LINK");

            if (management.getGraphIndex("byStableId") == null) {
                PropertyKey stableId = management.getPropertyKey("stableId");

                management.buildIndex("byStableId", Vertex.class)
                        .addKey(stableId)
                        .unique()
                        .buildCompositeIndex();

                indexCreated = true;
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

        if (indexCreated) {
            try {
                ManagementSystem.awaitGraphIndexStatus(graph, "byStableId")
                        .status(SchemaStatus.REGISTERED)
                        .call();

                JanusGraphManagement indexManagement = graph.openManagement();

                try {
                    JanusGraphIndex index =
                            indexManagement.getGraphIndex("byStableId");

                    indexManagement.updateIndex(
                            index,
                            SchemaAction.REINDEX
                    ).get();

                    indexManagement.commit();

                } catch (Exception exception) {
                    if (indexManagement.isOpen()) {
                        indexManagement.rollback();
                    }

                    throw exception;
                }

                ManagementSystem.awaitGraphIndexStatus(graph, "byStableId")
                        .status(SchemaStatus.ENABLED)
                        .call();

            } catch (Exception exception) {
                throw new IllegalStateException(
                        "Cannot build or enable JanusGraph composite index",
                        exception
                );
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