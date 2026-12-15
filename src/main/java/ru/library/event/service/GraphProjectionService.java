
package ru.library.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.JanusGraph;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.library.event.couch.CouchDbClient;
import ru.library.event.model.Event;
import ru.library.event.model.UserAccount;
import ru.library.event.model.UserRole;
import ru.library.event.repository.CouchDbEventRepository;
import ru.library.event.repository.UserAccountRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class GraphProjectionService {

    private final JanusGraph graph;
    private final UserAccountRepository userRepository;
    private final CouchDbEventRepository eventRepository;
    private final CouchDbClient couch;

    public GraphProjectionService(
            JanusGraph graph,
            UserAccountRepository userRepository,
            CouchDbEventRepository eventRepository,
            CouchDbClient couch
    ) {
        this.graph = graph;
        this.userRepository = userRepository;
        this.eventRepository = eventRepository;
        this.couch = couch;
    }

    @Transactional(readOnly = true)
    public synchronized Map<String, Object> synchronize() {

        List<UserAccount> users = userRepository.findAll();
        List<Event> events = eventRepository.findAll();

        JsonNode actionResult = couch.find(
                Map.of("type", "action"),
                List.of(),
                10000,
                0,
                null
        );

        List<JsonNode> actions = new ArrayList<>();

        actionResult.path("docs").forEach(actions::add);

        Set<String> userIds = new HashSet<>();
        Set<String> eventIds = new HashSet<>();

        users.forEach(user -> userIds.add(user.getId()));
        events.forEach(event -> eventIds.add(event.getId()));

        try {

            graph.traversal().V().drop().iterate();

            Map<String, Vertex> roleVertices = createRoles();
            Map<String, Vertex> permissionVertices = createPermissions();

            Map<String, Vertex> userVertices = new LinkedHashMap<>();
            Map<String, Vertex> eventVertices = new LinkedHashMap<>();

            for (UserAccount user : users) {

                String role = user.getRole() == null
                        ? UserRole.USER.name()
                        : user.getRole().name();

                Vertex vertex = graph.addVertex(
                        T.label, "User",
                        "stableId", "user:" + user.getId(),
                        "sourceId", user.getId(),
                        "name", user.getDisplayName(),
                        "roleName", role
                );

                if (user.getCreatedAt() != null) {
                    vertex.property("createdAt", user.getCreatedAt().toString());
                }

                userVertices.put(user.getId(), vertex);

                Vertex roleVertex = roleVertices.get(role);

                if (roleVertex == null) {
                    roleVertex = roleVertices.get("USER");
                }

                connect(
                        vertex,
                        "HAS_ROLE",
                        roleVertex,
                        "has-role:" + user.getId() + ":" + role
                );
            }

            for (Event event : events) {

                Vertex vertex = graph.addVertex(
                        T.label, "Event",
                        "stableId", "event:" + event.getId(),
                        "sourceId", event.getId(),
                        "title", event.getTitle(),
                        "author", event.getAuthor(),
                        "category", event.getCategory(),
                        "availableCopies", event.getAvailableCopies(),
                        "schemaVersion", event.getSchemaVersion()
                );

                if (event.getCreatedAt() != null) {
                    vertex.property(
                            "createdAt",
                            event.getCreatedAt().toString()
                    );
                }

                eventVertices.put(event.getId(), vertex);
            }

            createRoleInheritance(roleVertices);

            createPermissionRelations(
                    roleVertices,
                    permissionVertices
            );

            int createdRelations = 0;

            Set<String> createdEdgeIds = new HashSet<>();

            for (JsonNode action : actions) {

                String actionType = action.path("action").asText();

                if (!"CREATE".equalsIgnoreCase(actionType)) {
                    continue;
                }

                String userId = action.path("userId").asText("");
                String eventId = action.path("eventId").asText("");

                if (!userIds.contains(userId)
                        || !eventIds.contains(eventId)) {
                    continue;
                }

                String edgeId = "created-event:" + userId + ":" + eventId;

                if (!createdEdgeIds.add(edgeId)) {
                    continue;
                }

                connect(
                        userVertices.get(userId),
                        "CREATED_EVENT",
                        eventVertices.get(eventId),
                        edgeId
                );

                createdRelations++;
            }

            graph.tx().commit();

            long vertexCount = graph.traversal().V().count().next();
            long edgeCount = graph.traversal().E().count().next();

            Map<String, Object> result = new LinkedHashMap<>();

            result.put("status", "synchronized");
            result.put("synchronizedAt", Instant.now().toString());

            result.put("sourceUsers", users.size());
            result.put("sourceEvents", events.size());
            result.put("sourceActions", actions.size());

            result.put("vertices", vertexCount);
            result.put("edges", edgeCount);
            result.put("createdEventRelations", createdRelations);

            result.put("storageBackend", "ScyllaDB");
            result.put("graphDatabase", "JanusGraph");

            return result;

        } catch (Exception exception) {

            graph.tx().rollback();

            throw new IllegalStateException(
                    "Graph synchronization failed",
                    exception
            );
        }
    }

    private Map<String, Vertex> createRoles() {

        Map<String, Vertex> roles = new LinkedHashMap<>();

        roles.put(
                "USER",
                createNamedVertex(
                        "Role",
                        "role:USER",
                        "USER",
                        "Пользователь"
                )
        );

        roles.put(
                "LIBRARIAN",
                createNamedVertex(
                        "Role",
                        "role:LIBRARIAN",
                        "LIBRARIAN",
                        "Библиотекарь"
                )
        );

        roles.put(
                "ADMIN",
                createNamedVertex(
                        "Role",
                        "role:ADMIN",
                        "ADMIN",
                        "Администратор"
                )
        );

        return roles;
    }

    private Map<String, Vertex> createPermissions() {

        Map<String, Vertex> permissions = new LinkedHashMap<>();

        permissions.put(
                "EVENT_READ",
                createNamedVertex(
                        "Permission",
                        "permission:EVENT_READ",
                        "EVENT_READ",
                        "Просмотр событий"
                )
        );

        permissions.put(
                "EVENT_CREATE",
                createNamedVertex(
                        "Permission",
                        "permission:EVENT_CREATE",
                        "EVENT_CREATE",
                        "Создание событий"
                )
        );

        permissions.put(
                "EVENT_UPDATE",
                createNamedVertex(
                        "Permission",
                        "permission:EVENT_UPDATE",
                        "EVENT_UPDATE",
                        "Изменение событий"
                )
        );

        permissions.put(
                "EVENT_DELETE",
                createNamedVertex(
                        "Permission",
                        "permission:EVENT_DELETE",
                        "EVENT_DELETE",
                        "Удаление событий"
                )
        );

        permissions.put(
                "USER_MANAGE",
                createNamedVertex(
                        "Permission",
                        "permission:USER_MANAGE",
                        "USER_MANAGE",
                        "Управление пользователями"
                )
        );

        permissions.put(
                "ROLE_MANAGE",
                createNamedVertex(
                        "Permission",
                        "permission:ROLE_MANAGE",
                        "ROLE_MANAGE",
                        "Управление ролями"
                )
        );

        return permissions;
    }

    private Vertex createNamedVertex(
            String label,
            String stableId,
            String code,
            String name
    ) {

        return graph.addVertex(
                T.label, label,
                "stableId", stableId,
                "code", code,
                "name", name
        );
    }

    private void createRoleInheritance(
            Map<String, Vertex> roles
    ) {

        connect(
                roles.get("ADMIN"),
                "INHERITS_ROLE",
                roles.get("LIBRARIAN"),
                "inherits:ADMIN:LIBRARIAN"
        );

        connect(
                roles.get("LIBRARIAN"),
                "INHERITS_ROLE",
                roles.get("USER"),
                "inherits:LIBRARIAN:USER"
        );
    }

    private void createPermissionRelations(
            Map<String, Vertex> roles,
            Map<String, Vertex> permissions
    ) {

        connect(
                roles.get("USER"),
                "GRANTS_PERMISSION",
                permissions.get("EVENT_READ"),
                "grants:USER:EVENT_READ"
        );

        connect(
                roles.get("LIBRARIAN"),
                "GRANTS_PERMISSION",
                permissions.get("EVENT_CREATE"),
                "grants:LIBRARIAN:EVENT_CREATE"
        );

        connect(
                roles.get("LIBRARIAN"),
                "GRANTS_PERMISSION",
                permissions.get("EVENT_UPDATE"),
                "grants:LIBRARIAN:EVENT_UPDATE"
        );

        connect(
                roles.get("ADMIN"),
                "GRANTS_PERMISSION",
                permissions.get("EVENT_DELETE"),
                "grants:ADMIN:EVENT_DELETE"
        );

        connect(
                roles.get("ADMIN"),
                "GRANTS_PERMISSION",
                permissions.get("USER_MANAGE"),
                "grants:ADMIN:USER_MANAGE"
        );

        connect(
                roles.get("ADMIN"),
                "GRANTS_PERMISSION",
                permissions.get("ROLE_MANAGE"),
                "grants:ADMIN:ROLE_MANAGE"
        );
    }

    private void connect(
            Vertex from,
            String label,
            Vertex to,
            String stableId
    ) {

        Edge edge = from.addEdge(label, to);
        edge.property("stableId", stableId);
    }
}
