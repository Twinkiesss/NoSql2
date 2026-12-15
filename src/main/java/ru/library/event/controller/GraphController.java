
package ru.library.event.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import ru.library.event.service.GraphProjectionService;
import ru.library.event.service.GraphQueryService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/graph")
@CrossOrigin(origins = "*")
public class GraphController {

    private final GraphProjectionService projectionService;
    private final GraphQueryService queryService;

    public GraphController(
            GraphProjectionService projectionService,
            GraphQueryService queryService
    ) {
        this.projectionService = projectionService;
        this.queryService = queryService;
    }

    // Full reconciliation with source databases

    @PostMapping("/sync")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> synchronize() {

        return ResponseEntity.ok(
                projectionService.synchronize()
        );
    }

    // One-hop and two-hop neighbors

    @GetMapping("/neighbors")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<GraphQueryService.NeighborResponse>> neighbors(
            @RequestParam String vertexId,
            @RequestParam(defaultValue = "1") int depth
    ) {

        return ResponseEntity.ok(
                queryService.neighbors(vertexId, depth)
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
            @RequestParam(defaultValue = "500") int depth
    ) {

        return ResponseEntity.ok(
                queryService.benchmarkDeep(vertices, depth)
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
