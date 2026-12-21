package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

@Tag(name = "6. 安全审计日志（仅 ADMIN）", description = "系统关键操作审计追踪查询")
@RestController
@RequestMapping("/api/v1/audit-logs")
public class AuditLogController {
    private final SysAuditLogMapper auditLogMapper;
    private final SysUserMapper userMapper;

    public AuditLogController(SysAuditLogMapper auditLogMapper, SysUserMapper userMapper) {
        this.auditLogMapper = auditLogMapper;
        this.userMapper = userMapper;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(defaultValue = "50") int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        List<SysAuditLog> logs = auditLogMapper.selectList(
                new LambdaQueryWrapper<SysAuditLog>()
                        .orderByDesc(SysAuditLog::getCreatedAt)
                        .last("LIMIT " + safeLimit));

        Map<Long, SysUser> userMap = new HashMap<>();
        for (SysUser u : userMapper.selectList(null)) {
            userMap.put(u.getId(), u);
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (SysAuditLog log : logs) {
            SysUser user = log.getUserId() != null ? userMap.get(log.getUserId()) : null;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", log.getId());
            item.put("userId", log.getUserId());
            item.put("username", user != null ? user.getUsername() : null);
            item.put("realName", user != null ? user.getRealName() : null);
            item.put("action", log.getAction());
            item.put("target", log.getTarget());
            item.put("clientIp", log.getClientIp());
            item.put("createdAt", log.getCreatedAt());
            result.add(item);
        }
        return ApiResponse.ok(result);
    }
}
