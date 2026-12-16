package ru.library.event.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Debounced background synchronization of the graph projection after CRUD changes.
 * Also performs an optional periodic reconciliation/sync as a safety net.
 */
@Component
public class GraphAutoSync implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GraphAutoSync.class);

    private final GraphProjectionService projectionService;
    private final ScheduledExecutorService scheduler;
    private final long debounceMs;
    private final Object lock = new Object();

    private ScheduledFuture<?> pending;

    public GraphAutoSync(
            GraphProjectionService projectionService,
            @Value("${janusgraph.auto-sync-debounce-ms:1500}") long debounceMs,
            @Value("${janusgraph.periodic-sync-ms:300000}") long periodicMs
    ) {
        this.projectionService = projectionService;
        this.debounceMs = Math.max(0, debounceMs);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "graph-auto-sync");
            thread.setDaemon(true);
            return thread;
        });

        if (periodicMs > 0) {
            scheduler.scheduleWithFixedDelay(
                    () -> runSync("periodic"),
                    periodicMs,
                    periodicMs,
                    TimeUnit.MILLISECONDS
            );
        }
    }

    public void requestSync(String reason) {
        synchronized (lock) {
            if (pending != null && !pending.isDone()) {
                return;
            }

            pending = scheduler.schedule(
                    () -> {
                        synchronized (lock) {
                            pending = null;
                        }
                        runSync(reason);
                    },
                    debounceMs,
                    TimeUnit.MILLISECONDS
            );
        }
    }

    private void runSync(String reason) {
        try {
            Map<String, Object> result = projectionService.synchronize();
            log.info(
                    "Graph auto-sync completed ({}): createdV={}, updatedV={}, deletedV={}, createdE={}, deletedE={}",
                    reason,
                    result.get("createdVertices"),
                    result.get("updatedVertices"),
                    result.get("deletedVertices"),
                    result.get("createdEdges"),
                    result.get("deletedEdges")
            );
        } catch (Exception exception) {
            log.warn("Graph auto-sync failed ({}): {}", reason, exception.getMessage());
        }
    }

    @PreDestroy
    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
