package com.utfp.traffic.infra;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.Ordered;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.ParserContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;

/**
 * 声明式 @AuditLog AOP 切面（优先级 Ordered.HIGHEST_PRECEDENCE + 30，位于 @RateLimit 与 @Idempotent 之后）。
 * - 目标方法抛异常时不记录；
 * - 返回 ApiResponse 且 code < 200 || code >= 300 不记录；
 * - 返回 ResponseEntity 且 !statusCode.is2xxSuccessful() 不记录；
 * - 配置 condition 且 SpEL 求值非 true 不记录；
 * - 在主线程提取 userId、remoteAddr 与 SpEL target（截断至 100 字符），委托 AsyncAuditLogService 异步落库。
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class AuditLogAspect {
    private static final Logger log = LoggerFactory.getLogger(AuditLogAspect.class);
    private static final int MAX_TARGET_LENGTH = 100;

    private final AsyncAuditLogService asyncAuditLogService;
    private final ExpressionParser expressionParser = new SpelExpressionParser();
    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    public AuditLogAspect(AsyncAuditLogService asyncAuditLogService) {
        this.asyncAuditLogService = asyncAuditLogService;
    }

    @Around("@annotation(auditLog)")
    public Object around(ProceedingJoinPoint pjp, AuditLog auditLog) throws Throwable {
        Object result = pjp.proceed();

        if (asyncAuditLogService == null || !isSuccessfulResult(result)) {
            return result;
        }

        StandardEvaluationContext context = null;
        String condition = auditLog.condition();
        if (condition != null && !condition.isBlank()) {
            context = buildEvaluationContext(pjp, result);
            if (!evaluateCondition(condition, context)) {
                return result;
            }
        }

        String resolvedTarget = "";
        String targetExpr = auditLog.target();
        if (targetExpr != null && !targetExpr.isBlank()) {
            if (context == null) {
                context = buildEvaluationContext(pjp, result);
            }
            resolvedTarget = evaluateTarget(targetExpr, context);
        }
        resolvedTarget = truncate(resolvedTarget, MAX_TARGET_LENGTH);

        Object[] args = pjp.getArgs();
        Long userId = resolveUserId(args);
        String clientIp = resolveRemoteAddr(args);

        try {
            asyncAuditLogService.recordAsync(userId, auditLog.action(), resolvedTarget, clientIp);
        } catch (Exception ex) {
            log.warn("触发异步审计日志记录失败 (action={}, target={}): {}",
                    auditLog.action(), resolvedTarget, ex.getMessage());
        }

        return result;
    }

    private boolean isSuccessfulResult(Object result) {
        if (result instanceof ApiResponse<?> apiResp) {
            int code = apiResp.getCode();
            return code >= 200 && code < 300;
        }
        if (result instanceof ResponseEntity<?> respEntity) {
            return respEntity.getStatusCode().is2xxSuccessful();
        }
        return true;
    }

    private StandardEvaluationContext buildEvaluationContext(ProceedingJoinPoint pjp, Object result) {
        StandardEvaluationContext context = new StandardEvaluationContext();
        Object[] args = pjp.getArgs();
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                context.setVariable("p" + i, args[i]);
                context.setVariable("a" + i, args[i]);
            }
            Method method = resolveMethod(pjp);
            if (method != null) {
                String[] paramNames = parameterNameDiscoverer.getParameterNames(method);
                if (paramNames != null) {
                    int bound = Math.min(paramNames.length, args.length);
                    for (int i = 0; i < bound; i++) {
                        if (paramNames[i] != null && !paramNames[i].isBlank()) {
                            context.setVariable(paramNames[i], args[i]);
                        }
                    }
                }
            }
        }
        context.setVariable("result", result);
        return context;
    }

    private Method resolveMethod(ProceedingJoinPoint pjp) {
        if (pjp.getSignature() instanceof MethodSignature methodSignature) {
            Method method = methodSignature.getMethod();
            Object target = pjp.getTarget();
            if (target != null) {
                return AopUtils.getMostSpecificMethod(method, target.getClass());
            }
            return method;
        }
        return null;
    }

    private boolean evaluateCondition(String conditionExpr, StandardEvaluationContext context) {
        try {
            Boolean value = expressionParser.parseExpression(conditionExpr).getValue(context, Boolean.class);
            return Boolean.TRUE.equals(value);
        } catch (Exception ex) {
            log.warn("审计日志 condition SpEL 求值失败 (expr={}): {}", conditionExpr, ex.getMessage());
            return false;
        }
    }

    private String evaluateTarget(String targetExpr, StandardEvaluationContext context) {
        String trimmed = targetExpr.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            Expression expression;
            if (trimmed.contains("#{")) {
                expression = expressionParser.parseExpression(trimmed, ParserContext.TEMPLATE_EXPRESSION);
            } else if (trimmed.contains("#") || trimmed.contains("'")) {
                expression = expressionParser.parseExpression(trimmed);
            } else {
                return trimmed;
            }
            Object value = expression.getValue(context);
            return value == null ? "" : String.valueOf(value);
        } catch (Exception ex) {
            log.warn("审计日志 target SpEL 求值失败 (expr={}): {}", targetExpr, ex.getMessage());
            return trimmed;
        }
    }

    private String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() > maxLen ? value.substring(0, maxLen) : value;
    }

    private Long resolveUserId(Object[] args) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long fromContext = extractUserId(auth);
        if (fromContext != null) {
            return fromContext;
        }
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof Authentication argAuth) {
                    Long fromArg = extractUserId(argAuth);
                    if (fromArg != null) {
                        return fromArg;
                    }
                }
            }
        }
        return null;
    }

    private Long extractUserId(Authentication auth) {
        if (auth != null && auth.getPrincipal() instanceof JwtAuthFilter.LoginUser loginUser) {
            return loginUser.userId();
        }
        return null;
    }

    private String resolveRemoteAddr(Object[] args) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            HttpServletRequest request = servletAttrs.getRequest();
            if (request != null && request.getRemoteAddr() != null && !request.getRemoteAddr().isBlank()) {
                return request.getRemoteAddr().trim();
            }
        }
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof HttpServletRequest request
                        && request.getRemoteAddr() != null
                        && !request.getRemoteAddr().isBlank()) {
                    return request.getRemoteAddr().trim();
                }
            }
        }
        return "unknown";
    }
}
