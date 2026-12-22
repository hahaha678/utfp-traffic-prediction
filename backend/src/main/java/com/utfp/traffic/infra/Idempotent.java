package com.utfp.traffic.infra;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 基于 X-Idempotency-Key 请求头的接口幂等防重注解。
 * 未携带 X-Idempotency-Key 时自动跳过，保持对存量调用方 100% 向后兼容。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Idempotent {

    /**
     * 幂等防重锁 TTL（秒），默认 10 秒。
     */
    int ttlSeconds() default 10;

    /**
     * 触发重复提交冲突时的提示文案。
     */
    String message() default "请勿重复提交，相同幂等键的请求正在处理中或已完成";
}
