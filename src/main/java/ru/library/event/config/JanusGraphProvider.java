package ru.library.event.config;

import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.library.event.exception.GraphUnavailableException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Opens the JanusGraph instance lazily so that PostgreSQL/CouchDB/Etcd/ScyllaDB
 * CRUD endpoints of labs 1-3 remain available even when the graph backend is down.
 */
@Component
public class JanusGraphProvider implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JanusGraphProvider.class);

    private final String hostname;
    private final int port;
    private final String datacenter;
    private final String keyspace;
    private final int replicationFactor;
    private final String readConsistency;
    private final String writeConsistency;
    private final JanusGraphSchemaInitializer schemaInitializer;

    private JanusGraph graph;
    private String lastError;
    private Instant lastAttemptAt;

    public JanusGraphProvider(
            @Value("${janusgraph.storage.hostname}") String hostname,
            @Value("${janusgraph.storage.port}") int port,
            @Value("${janusgraph.storage.datacenter}") String datacenter,
            @Value("${janusgraph.storage.keyspace}") String keyspace,
            @Value("${janusgraph.storage.replication-factor}") int replicationFactor,
            @Value("${janusgraph.storage.read-consistency}") String readConsistency,
            @Value("${janusgraph.storage.write-consistency}") String writeConsistency,
            JanusGraphSchemaInitializer schemaInitializer
    ) {
        this.hostname = hostname;
        this.port = port;
        this.datacenter = datacenter;
        this.keyspace = keyspace;
        this.replicationFactor = replicationFactor;
        this.readConsistency = readConsistency;
        this.writeConsistency = writeConsistency;
        this.schemaInitializer = schemaInitializer;
    }

    public synchronized JanusGraph get() {
        if (graph != null && graph.isOpen()) {
            return graph;
        }

        graph = null;
        lastAttemptAt = Instant.now();

        try {
            JanusGraph opened = JanusGraphFactory.build()
                    .set("storage.backend", "cql")
                    .set("storage.hostname", hostname)
                    .set("storage.port", port)
                    .set("storage.cql.keyspace", keyspace)
                    .set("storage.cql.local-datacenter", datacenter)
                    .set("storage.cql.replication-strategy-class", "NetworkTopologyStrategy")
                    .set(
                            "storage.cql.replication-strategy-options",
                            new String[]{datacenter, Integer.toString(replicationFactor)}
                    )
                    .set("storage.cql.replication-factor", replicationFactor)
                    .set("storage.cql.read-consistency-level", readConsistency)
                    .set("storage.cql.write-consistency-level", writeConsistency)
                    .set("storage.batch-loading", false)
                    .set("cache.db-cache", true)
                    .set("cache.db-cache-time", 60000)
                    .open();

            try {
                schemaInitializer.initializeSchema(opened);
            } catch (RuntimeException exception) {
                opened.close();
                throw exception;
            }

            graph = opened;
            lastError = null;
            log.info("Connected to JanusGraph at {}:{} (keyspace={})", hostname, port, keyspace);
            return graph;
        } catch (Exception exception) {
            lastError = describe(exception);
            log.warn(
                    "JanusGraph is unavailable ({}:{}): {}. Existing CRUD endpoints remain available.",
                    hostname,
                    port,
                    lastError
            );
            throw new GraphUnavailableException(
                    "JanusGraph is unavailable: " + lastError,
                    exception
            );
        }
    }

    public synchronized boolean isAvailable() {
        return graph != null && graph.isOpen();
    }

    public synchronized Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", graph != null && graph.isOpen());
        result.put("storageBackend", "ScyllaDB");
        result.put("graphDatabase", "JanusGraph");
        result.put("hostname", hostname);
        result.put("port", port);
        result.put("keyspace", keyspace);
        result.put("lastAttemptAt", lastAttemptAt == null ? null : lastAttemptAt.toString());
        result.put("lastError", lastError);
        return result;
    }

    @Override
    public synchronized void close() {
        if (graph != null) {
            try {
                if (graph.isOpen()) {
                    graph.close();
                }
            } catch (Exception exception) {
                log.warn("Error while closing JanusGraph: {}", exception.getMessage());
            } finally {
                graph = null;
            }
        }
    }

    private static String describe(Exception exception) {
        Throwable current = exception;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            return current.getClass().getSimpleName();
        }
        String root = current.getClass().getSimpleName() + ": " + message;
        String outer = exception.getMessage();
        return (outer == null || outer.isBlank() || exception == current)
                ? root
                : outer + " (" + root + ")";
    }
}
