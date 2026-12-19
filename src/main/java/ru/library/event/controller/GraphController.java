
package ru.library.event.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import ru.library.event.config.JanusGraphProvider;
import ru.library.event.service.GraphProjectionService;
import ru.library.event.service.GraphQueryService;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/graph")
@CrossOrigin(origins = "*")
public class GraphController {

    private final GraphProjectionService projectionService;
    private final GraphQueryService queryService;
    private final JanusGraphProvider graphProvider;

    public GraphController(
            GraphProjectionService projectionService,
            GraphQueryService queryService,
            JanusGraphProvider graphProvider
    ) {
        this.projectionService = projectionService;
        this.queryService = queryService;
        this.graphProvider = graphProvider;
    }

    @GetMapping("/health")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.putAll(graphProvider.status());
        result.put("lastSync", projectionService.projectionStatus());
        return ResponseEntity.ok(result);
    }

    // Incremental synchronization with source databases

    @PostMapping("/sync")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> synchronize() {

        return ResponseEntity.ok(
                projectionService.synchronize()
        );
    }

    // Read-only reconciliation report against PostgreSQL/CouchDB

    @GetMapping("/reconcile")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> reconcile() {

        return ResponseEntity.ok(
                projectionService.reconcile()
        );
    }

    // Genre-based recommendations for current user or selected user

    @GetMapping("/recommendations/{userId}")
    public ResponseEntity<List<GraphQueryService.RecommendationResponse>> recommendations(
            @PathVariable String userId,
            Authentication authentication
    ) {
        boolean isAdmin = authentication.getAuthorities()
                .stream()
                .anyMatch(authority ->
                        authority.getAuthority().equals("ROLE_ADMIN")
                );

        boolean isOwner = authentication.getName()
                .equalsIgnoreCase(userId);

        if (!isAdmin && !isOwner) {
            throw new AccessDeniedException(
                    "You can only view your own recommendations"
            );
        }

        return ResponseEntity.ok(
                queryService.recommendations(userId)
        );
    }

    // One-hop and two-hop neighbors

    @GetMapping("/neighbors")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<GraphQueryService.NeighborResponse>> neighbors(
            @RequestParam String vertexId,
            @RequestParam(defaultValue = "1") int depth,
            @RequestParam(defaultValue = "both") String direction
    ) {

        return ResponseEntity.ok(
                queryService.neighbors(vertexId, depth, direction)
        );
    }

    // Effective inherited permissions

    @GetMapping("/users/{userId}/permissions")
    public ResponseEntity<List<String>> permissions(
            @PathVariable String userId,
            Authentication authentication
    ) {

        boolean isAdmin = authentication.getAuthorities()
                .stream()
                .anyMatch(authority ->
                        authority.getAuthority().equals("ROLE_ADMIN")
                );

        boolean isOwner = authentication.getName()
                .equalsIgnoreCase(userId);

        if (!isAdmin && !isOwner) {
            throw new AccessDeniedException(
                    "You can only view your own permissions"
            );
        }

        return ResponseEntity.ok(
                queryService.effectivePermissions(userId)
        );
    }

    // Connected components through TinkerPop GraphComputer

    @GetMapping("/components")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<GraphQueryService.ComponentResponse>>
    connectedComponents() {

        return ResponseEntity.ok(
                queryService.connectedComponents()
        );
    }

    // Connected components of the Event-Genre subgraph through TinkerPop GraphComputer

    @GetMapping({"/genre-components", "/components/genres", "/components/genre"})
    public ResponseEntity<List<GraphQueryService.ComponentResponse>>
    genreComponents() {

        return ResponseEntity.ok(
                queryService.genreComponents()
        );
    }

    // JanusGraph traversal profile

    @GetMapping("/profile")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> profile(
            @RequestParam String vertexId
    ) {

        return ResponseEntity.ok(
                queryService.profile(vertexId)
        );
    }

    // Sparse graph deep traversal experiment

    @PostMapping("/benchmark/deep")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<GraphQueryService.BenchmarkResponse>
    benchmarkDeep(
            @RequestParam(defaultValue = "1000") int vertices,
            @RequestParam(defaultValue = "500") int depth,
            @RequestParam(defaultValue = "5") int runs,
            @RequestParam(defaultValue = "1") int warmup
    ) {

        return ResponseEntity.ok(
                queryService.benchmarkDeep(vertices, depth, runs, warmup)
        );
    }

    @PostMapping("/benchmark/suite")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<GraphQueryService.BenchmarkSuiteResponse>
    benchmarkSuite(
            @RequestParam(defaultValue = "1000") int vertices,
            @RequestParam(defaultValue = "100,300,600,900") String depths,
            @RequestParam(defaultValue = "20") int runs,
            @RequestParam(defaultValue = "3") int warmup
    ) {
        List<Integer> depthList = Arrays.stream(depths.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(Integer::parseInt)
                .toList();

        return ResponseEntity.ok(
                queryService.benchmarkDeepSuite(vertices, depthList, runs, warmup)
        );
    }

    // Graph statistics

    @GetMapping("/statistics")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> statistics() {

        return ResponseEntity.ok(
                queryService.statistics()
        );
    }
}
