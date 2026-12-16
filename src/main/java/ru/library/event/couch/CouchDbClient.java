package ru.library.event.couch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;

@Component
public class CouchDbClient {
    private final RestClient client;
    private final ObjectMapper mapper;
    private final String database;
    private final String baseUrl;

    public CouchDbClient(@Value("${couchdb.primary-url}") String url,
                         @Value("${couchdb.username}") String username,
                         @Value("${couchdb.password}") String password,
                         @Value("${couchdb.database}") String database,
                         ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
        this.baseUrl = url;
        this.client = RestClient.builder()
                .baseUrl(url)
                .defaultHeaders(h -> h.setBasicAuth(username, password))
                .build();
    }
    public String baseUrl() {
        return baseUrl;
    }
    public String database() {
        return database;
    }

    public JsonNode get(String path) {
        return client.get().uri(path).retrieve().body(JsonNode.class);
    }

    public JsonNode getOrNull(String path) {
        try {
            return get(path);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) return null;
            throw e;
        }
    }

    public JsonNode put(String path, Object body) {
        return client.put().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().body(JsonNode.class);
    }

    public JsonNode post(String path, Object body) {
        return client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().body(JsonNode.class);
    }

    public void delete(String path) {
        client.delete().uri(path).retrieve().toBodilessEntity();
    }

    public boolean exists(String path) {
        try {
            client.get().uri(path).retrieve().toBodilessEntity();
            return true;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) return false;
            throw e;
        }
    }

    public JsonNode find(Map<String, Object> selector, java.util.List<Map<String, String>> sort,
                         int limit, int skip, String fields) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("selector", selector);
        if (sort != null && !sort.isEmpty()) body.put("sort", sort);
        body.put("limit", limit);
        body.put("skip", skip);
        if (fields != null && !fields.isBlank()) {
            body.put("fields", java.util.Arrays.stream(fields.split(","))
                    .map(String::trim).filter(s -> !s.isBlank()).toList());
        }
        return post("/" + database + "/_find", body);
    }

    /**
     * Reads all matching documents using Mango bookmark pagination (with skip fallback).
     * Avoids the hard 10 000 document limit of a single _find request.
     */
    public java.util.List<JsonNode> findAll(
            Map<String, Object> selector,
            java.util.List<Map<String, String>> sort,
            int pageSize
    ) {
        int safePageSize = Math.max(1, Math.min(1000, pageSize));
        java.util.List<JsonNode> documents = new java.util.ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();

        String bookmark = null;
        int skip = 0;

        while (true) {
            Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("selector", selector);
            if (sort != null && !sort.isEmpty()) {
                body.put("sort", sort);
            }
            body.put("limit", safePageSize);

            if (bookmark != null && !bookmark.isBlank()) {
                body.put("bookmark", bookmark);
            } else if (skip > 0) {
                body.put("skip", skip);
            }

            JsonNode page = post("/" + database + "/_find", body);
            JsonNode docs = page.path("docs");
            int pageCount = docs.size();
            int added = 0;

            for (JsonNode document : docs) {
                String id = document.path("_id").asText("");
                if (id.isBlank() || seenIds.add(id)) {
                    documents.add(document);
                    added++;
                }
            }

            if (pageCount < safePageSize || added == 0) {
                break;
            }

            String nextBookmark = page.path("bookmark").asText("");
            if (!nextBookmark.isBlank()) {
                if (nextBookmark.equals(bookmark)) {
                    break;
                }
                bookmark = nextBookmark;
            } else {
                skip += pageCount;
            }
        }

        return documents;
    }

    public JsonNode view(String designDoc, String viewName, Map<String, String> params) {
        return client.get().uri(builder -> {
            builder.path("/{database}/_design/{design}/_view/{view}");
            params.forEach(builder::queryParam);
            return builder.build(database, designDoc, viewName);
        }).retrieve().body(JsonNode.class);
    }

    public int count(Map<String, Object> selector) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("selector", selector);
        body.put("fields", java.util.List.of("_id"));
        body.put("limit", 100000);
        JsonNode result = post("/" + database + "/_find", body);
        return result.path("docs").size();
    }

    public JsonNode explain(Map<String, Object> selector, java.util.List<Map<String, String>> sort) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("selector", selector);
        if (sort != null && !sort.isEmpty()) body.put("sort", sort);
        return post("/" + database + "/_explain", body);
    }

    public ObjectMapper mapper() {
        return mapper;
    }
}
