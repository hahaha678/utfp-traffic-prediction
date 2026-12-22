package com.utfp.traffic.infra;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 全局声明式接口限流注解（支持 Redis Lua 原子计数与 Caffeine 多窗口有界降级）。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimit {

    /**
     * 限流维度：IP（严格取 request.getRemoteAddr()）或 USER（登录 userId，未登录降级 IP）。
     */
    Dimension dimension() default Dimension.USER;

    /**
     * 单个时间窗口内允许的最大请求数。
     */
    int maxRequests() default 60;

    /**
     * 滑动/固定时间窗口长度（秒）。
     */
    int windowSeconds() default 60;

    /**
     * 自定义限流分组 key，默认为空（取 类名.方法名）。
     */
    String key() default "";

    /**
     * 超限时返回的提示文案。
     */
    String message() default "请求过于频繁，请稍后再试";

    enum Dimension {
        IP,
        USER
    }
}
