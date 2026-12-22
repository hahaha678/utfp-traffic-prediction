package com.utfp.traffic.infra;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式安全审计日志注解，配合 AuditLogAspect 在目标方法成功返回后异步落库。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AuditLog {

    /**
     * 审计动作编码（如 CREATE_USER、HANDLE_ALERT、START_SIMULATOR）。
     */
    String action();

    /**
     * 操作对象摘要，支持 SpEL 表达式（可引用参数名、#p0/#a0 与 #result）或纯文本，超过 100 字符自动截断。
     */
    String target() default "";

    /**
     * 可选 SpEL 触发条件，配置后仅当求值结果为 true 时记录审计日志。
     */
    String condition() default "";
}
