package com.utfp.traffic.service;

import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 非核心审计日志异步落库服务，使用独立有界线程池 asyncAuditExecutor 避免阻塞主请求链路。
 */
@Service
public class AsyncAuditLogService {
    private static final Logger log = LoggerFactory.getLogger(AsyncAuditLogService.class);

    private final SysAuditLogMapper auditLogMapper;

    public AsyncAuditLogService(SysAuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    @Async(ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR)
    public void recordAsync(SysAuditLog auditLog) {
        doInsert(auditLog);
    }

    @Async(ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR)
    public void recordAsync(Long userId, String action, String target, String clientIp) {
        SysAuditLog entity = new SysAuditLog();
        entity.setUserId(userId);
        entity.setAction(action);
        entity.setTarget(target);
        entity.setClientIp(clientIp);
        doInsert(entity);
    }

    private void doInsert(SysAuditLog auditLog) {
        if (auditLog == null) {
            return;
        }
        try {
            auditLogMapper.insert(auditLog);
        } catch (Exception ex) {
            log.warn("异步写入安全审计日志失败 (action={}, target={}): {}",
                    auditLog.getAction(), auditLog.getTarget(), ex.getMessage());
        }
    }
}
