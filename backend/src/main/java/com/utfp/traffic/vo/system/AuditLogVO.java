package com.utfp.traffic.vo.system;

import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;

import java.time.LocalDateTime;

/**
 * 安全审计日志视图。
 */
public record AuditLogVO(
        Long id,
        Long userId,
        String username,
        String realName,
        String action,
        String target,
        String clientIp,
        LocalDateTime createdAt
) {
    public static AuditLogVO from(SysAuditLog log, SysUser user) {
        return new AuditLogVO(
                log.getId(),
                log.getUserId(),
                user != null ? user.getUsername() : null,
                user != null ? user.getRealName() : null,
                log.getAction(),
                log.getTarget(),
                log.getClientIp(),
                log.getCreatedAt()
        );
    }
}
