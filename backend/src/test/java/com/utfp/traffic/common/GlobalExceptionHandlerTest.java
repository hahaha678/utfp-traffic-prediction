package com.utfp.traffic.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private HttpStatus statusOf(String methodName, Class<?>... paramTypes) throws Exception {
        ResponseStatus ann = GlobalExceptionHandler.class
                .getMethod(methodName, paramTypes)
                .getAnnotation(ResponseStatus.class);
        assertNotNull(ann, methodName + " should declare @ResponseStatus");
        return ann.value();
    }

    @Test
    void handleNoResourceFoundReturns404() throws Exception {
        ApiResponse<Void> resp = handler.handleNoResourceFound(new NoResourceFoundException(HttpMethod.GET, "/api/v1/nope"));
        assertEquals(404, resp.getCode());
        assertEquals(HttpStatus.NOT_FOUND, statusOf("handleNoResourceFound", NoResourceFoundException.class));
    }

    @Test
    void handleNotAcceptableReturns406() throws Exception {
        ApiResponse<Void> resp = handler.handleNotAcceptable(
                new HttpMediaTypeNotAcceptableException(List.of(MediaType.APPLICATION_JSON)));
        assertEquals(406, resp.getCode());
        assertEquals(HttpStatus.NOT_ACCEPTABLE, statusOf("handleNotAcceptable", HttpMediaTypeNotAcceptableException.class));
    }

    @Test
    void handleMethodNotSupportedReturns405() throws Exception {
        ApiResponse<Void> resp = handler.handleMethodNotSupported(new HttpRequestMethodNotSupportedException("PATCH"));
        assertEquals(405, resp.getCode());
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED,
                statusOf("handleMethodNotSupported", HttpRequestMethodNotSupportedException.class));
    }

    @Test
    void handleGenericReturns500WithoutLeakingInternalMessage() throws Exception {
        ApiResponse<Void> resp = handler.handleGeneric(new RuntimeException("SQLException: secret_table_boom"));
        assertEquals(500, resp.getCode());
        assertEquals(GlobalExceptionHandler.GENERIC_ERROR_MESSAGE, resp.getMessage());
        assertFalse(resp.getMessage().contains("secret_table_boom"));
        assertFalse(resp.getMessage().contains("SQLException"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, statusOf("handleGeneric", Exception.class));
    }

    @Test
    void handleConflictStillReturns409ResponseEntity() {
        ResponseEntity<ApiResponse<Void>> resp = handler.handleConflict(new ConflictException("重复提交"));
        assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(409, resp.getBody().getCode());
    }

    @Test
    void handleTooManyRequestsStillReturns429WithRetryAfter() {
        ResponseEntity<ApiResponse<Void>> resp =
                handler.handleTooManyRequests(new TooManyRequestsException("太频繁", 42));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(429, resp.getBody().getCode());
        assertEquals("42", resp.getHeaders().getFirst("Retry-After"));
    }
}
