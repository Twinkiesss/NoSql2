
package ru.library.event.config;

import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JanusGraphConfiguration {

    @Bean(destroyMethod = "close")
    public JanusGraph janusGraph(
            @Value("${janusgraph.storage.hostname}") String hostname,
            @Value("${janusgraph.storage.port}") int port,
            @Value("${janusgraph.storage.datacenter}") String datacenter,
            @Value("${janusgraph.storage.keyspace}") String keyspace,
            @Value("${janusgraph.storage.replication-factor}") int replicationFactor,
            @Value("${janusgraph.storage.read-consistency}") String readConsistency,
            @Value("${janusgraph.storage.write-consistency}") String writeConsistency
    ) {

        return JanusGraphFactory.build()
                .set("storage.backend", "cql")
                .set("storage.hostname", hostname)
                .set("storage.port", port)
                .set("storage.cql.keyspace", keyspace)
                .set("storage.cql.local-datacenter", datacenter)

                .set("storage.cql.replication-strategy-class", "SimpleStrategy")
                .set("storage.cql.replication-factor", replicationFactor)

                .set("storage.cql.read-consistency-level", readConsistency)
                .set("storage.cql.write-consistency-level", writeConsistency)

                .set("storage.batch-loading", false)
                .set("cache.db-cache", true)
                .set("cache.db-cache-time", 60000)

                .open();
    }
}
