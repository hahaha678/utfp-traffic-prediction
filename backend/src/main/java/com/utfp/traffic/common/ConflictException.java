package com.utfp.traffic.common;

/**
 * 并发冲突或幂等防重异常，映射为 HTTP 409 Conflict。
 */
public class ConflictException extends RuntimeException {
    public ConflictException(String message) {
        super(message);
    }

    public ConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
