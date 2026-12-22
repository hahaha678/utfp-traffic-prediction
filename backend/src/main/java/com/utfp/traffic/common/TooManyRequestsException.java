package com.utfp.traffic.common;

/**
 * 限流或背压过载异常，映射为 HTTP 429 Too Many Requests 并携带 Retry-After 响应头。
 */
public class TooManyRequestsException extends RuntimeException {
    private final long retryAfterSeconds;

    public TooManyRequestsException(long retryAfterSeconds) {
        this("请求过于频繁，请稍后再试", retryAfterSeconds);
    }

    public TooManyRequestsException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
