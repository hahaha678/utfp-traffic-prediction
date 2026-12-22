package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.vo.system.AuditLogVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    public ApiResponse<List<AuditLogVO>> list(@RequestParam(defaultValue = "50") int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        Page<SysAuditLog> page = auditLogMapper.selectPage(
                Page.of(1, safeLimit, false),
                new LambdaQueryWrapper<SysAuditLog>().orderByDesc(SysAuditLog::getCreatedAt));
        List<SysAuditLog> logs = (page != null && page.getRecords() != null)
                ? page.getRecords()
                : Collections.emptyList();

        Set<Long> userIds = new LinkedHashSet<>();
        for (SysAuditLog log : logs) {
            if (log.getUserId() != null) {
                userIds.add(log.getUserId());
            }
        }

        Map<Long, SysUser> userMap = new HashMap<>();
        if (!userIds.isEmpty()) {
            List<SysUser> users = userMapper.selectByIds(userIds);
            if (users != null) {
                for (SysUser u : users) {
                    userMap.put(u.getId(), u);
                }
            }
        }

        List<AuditLogVO> result = new ArrayList<>(logs.size());
        for (SysAuditLog log : logs) {
            SysUser user = log.getUserId() != null ? userMap.get(log.getUserId()) : null;
            result.add(AuditLogVO.from(log, user));
        }
        return ApiResponse.ok(result);
    }
}
