package ru.library.event.controller;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void responseStatusExceptionKeepsOriginalHttpStatus() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleResponseStatus(new ResponseStatusException(
                        HttpStatus.PAYLOAD_TOO_LARGE,
                        "Graph is too large"
                ));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, response.getStatusCode());
        assertEquals("Graph is too large", response.getBody().getMessage());
        assertEquals(413, response.getBody().getStatus());
    }

    @Test
    void notFoundResponseStatusExceptionKeeps404() {
        ResponseEntity<GlobalExceptionHandler.ErrorResponse> response =
                handler.handleResponseStatus(new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Vertex not found"
                ));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals(404, response.getBody().getStatus());
    }
}
