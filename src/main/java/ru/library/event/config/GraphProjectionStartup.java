
package ru.library.event.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ru.library.event.service.GraphProjectionService;

@Component
public class GraphProjectionStartup {

    private static final Logger log =
            LoggerFactory.getLogger(GraphProjectionStartup.class);

    private final GraphProjectionService projectionService;
    private final boolean syncOnStartup;

    public GraphProjectionStartup(
            GraphProjectionService projectionService,
            @Value("${janusgraph.sync-on-startup:true}")
            boolean syncOnStartup
    ) {
        this.projectionService = projectionService;
        this.syncOnStartup = syncOnStartup;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void synchronizeAfterStartup() {

        if (!syncOnStartup) {
            log.info("JanusGraph startup synchronization disabled");
            return;
        }

        try {

            log.info("Starting JanusGraph projection synchronization");

            var result = projectionService.synchronize();

            log.info("JanusGraph synchronization completed: {}", result);

        } catch (Exception exception) {

            log.error(
                    "JanusGraph synchronization failed. " +
                            "Existing application services remain available.",
                    exception
            );
        }
    }
}
