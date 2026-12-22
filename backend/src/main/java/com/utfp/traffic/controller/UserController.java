package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.PredictionTask;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Tag(name = "9. 用户与角色管理（仅 ADMIN）", description = "系统账号的查询、新增、编辑、启停、密码重置与安全删除")
@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('ADMIN')")
public class UserController {
    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_DISPATCHER = "DISPATCHER";

    private final SysUserMapper userMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final PredictionTaskMapper predictionTaskMapper;
    private final CongestionAlertMapper congestionAlertMapper;
    private final PasswordEncoder passwordEncoder;
    private final UserAuthCacheService userAuthCacheService;
    private final AsyncAuditLogService asyncAuditLogService;

    public UserController(SysUserMapper userMapper,
                          SysAuditLogMapper auditLogMapper,
                          PredictionTaskMapper predictionTaskMapper,
                          CongestionAlertMapper congestionAlertMapper,
                          PasswordEncoder passwordEncoder) {
        this(userMapper, auditLogMapper, predictionTaskMapper, congestionAlertMapper,
                passwordEncoder, null, null);
    }

    @Autowired
    public UserController(SysUserMapper userMapper,
                          SysAuditLogMapper auditLogMapper,
                          PredictionTaskMapper predictionTaskMapper,
                          CongestionAlertMapper congestionAlertMapper,
                          PasswordEncoder passwordEncoder,
                          UserAuthCacheService userAuthCacheService,
                          AsyncAuditLogService asyncAuditLogService) {
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.predictionTaskMapper = predictionTaskMapper;
        this.congestionAlertMapper = congestionAlertMapper;
        this.passwordEncoder = passwordEncoder;
        this.userAuthCacheService = userAuthCacheService;
        this.asyncAuditLogService = asyncAuditLogService;
    }

    public record UserVO(Long id, String username, String realName, String role, Integer status, LocalDateTime createdAt) {}

    public record CreateUserRequest(String username, String password, String realName, String role, Integer status) {}

    public record UpdateUserRequest(String realName, String role, Integer status) {}

    public record ResetPasswordRequest(String newPassword) {}

    @Operation(summary = "分页查询用户列表", description = "支持按用户名或真实姓名关键字、角色、状态筛选，按 ID 升序分页返回脱敏用户信息")
    @GetMapping
    public ApiResponse<Map<String, Object>> list(@RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) String role,
                                                 @RequestParam(required = false) Integer status,
                                                 @RequestParam(required = false, defaultValue = "1") Integer page,
                                                 @RequestParam(required = false, defaultValue = "10") Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        int offset = (safePage - 1) * safeSize;

        Long totalObj = userMapper.selectCount(buildUserQuery(keyword, role, status));
        long total = totalObj != null ? totalObj : 0L;

        List<SysUser> rows = userMapper.selectList(
                buildUserQuery(keyword, role, status)
                        .orderByAsc(SysUser::getId)
                        .last("LIMIT " + offset + ", " + safeSize));
        List<UserVO> records = rows.stream().map(this::toVO).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("total", total);
        result.put("page", safePage);
        result.put("size", safeSize);
        return ApiResponse.ok(result);
    }

    @Operation(summary = "新增系统用户", description = "校验用户名唯一性与密码长度，使用 BCrypt 加密入库并写入审计日志")
    @Idempotent
    @PostMapping
    public ApiResponse<UserVO> create(@RequestBody CreateUserRequest req,
                                      Authentication auth,
                                      HttpServletRequest httpReq) {
        if (req == null) {
            throw new IllegalArgumentException("请求参数不能为空");
        }
        String username = req.username() == null ? "" : req.username().trim();
        if (username.isEmpty()) {
            throw new IllegalArgumentException("用户名不能为空");
        }
        if (username.length() > 50) {
            throw new IllegalArgumentException("用户名长度不能超过 50 个字符");
        }
        Long dupCount = userMapper.selectCount(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        if (dupCount != null && dupCount > 0) {
            throw new IllegalArgumentException("用户名已存在: " + username);
        }

        if (req.password() == null || req.password().isBlank() || req.password().length() < 6) {
            throw new IllegalArgumentException("密码长度不能少于 6 位");
        }

        String realName = req.realName() == null ? "" : req.realName().trim();
        if (realName.isEmpty()) {
            throw new IllegalArgumentException("真实姓名不能为空");
        }
        if (realName.length() > 50) {
            throw new IllegalArgumentException("真实姓名长度不能超过 50 个字符");
        }

        String role = normalizeAndValidateRole(req.role());
        Integer status = req.status() == null ? 1 : req.status();
        validateStatus(status);

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(req.password()));
        user.setRealName(realName);
        user.setRole(role);
        user.setStatus(status);
        userMapper.insert(user);

        SysUser saved = user.getId() != null ? userMapper.selectById(user.getId()) : null;
        if (saved == null) {
            saved = user;
        }
        if (userAuthCacheService != null && saved.getId() != null) {
            userAuthCacheService.evict(saved.getId());
        }

        writeAuditLog(auth, httpReq, "CREATE_USER",
                String.format("新增用户 #%s %s（角色=%s，状态=%s）",
                        saved.getId() != null ? saved.getId() : 0L,
                        saved.getUsername(),
                        saved.getRole(),
                        Integer.valueOf(1).equals(saved.getStatus()) ? "启用" : "停用"));
        return ApiResponse.ok(toVO(saved));
    }

    @Operation(summary = "编辑用户信息", description = "支持局部更新真实姓名、角色与状态，内置当前管理员自保护与唯一启用管理员保护")
    @PutMapping("/{id}")
    public ApiResponse<UserVO> update(@PathVariable Long id,
                                      @RequestBody UpdateUserRequest req,
                                      Authentication auth,
                                      HttpServletRequest httpReq) {
        if (req == null) {
            throw new IllegalArgumentException("请求参数不能为空");
        }
        SysUser existing = userMapper.selectById(id);
        if (existing == null) {
            return ApiResponse.fail(404, "用户不存在");
        }

        String targetRealName = existing.getRealName();
        if (req.realName() != null) {
            String trimmed = req.realName().trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("真实姓名不能为空");
            }
            if (trimmed.length() > 50) {
                throw new IllegalArgumentException("真实姓名长度不能超过 50 个字符");
            }
            targetRealName = trimmed;
        }

        String targetRole = existing.getRole();
        if (req.role() != null) {
            targetRole = normalizeAndValidateRole(req.role());
        }

        Integer targetStatus = existing.getStatus();
        if (req.status() != null) {
            validateStatus(req.status());
            targetStatus = req.status();
        }

        JwtAuthFilter.LoginUser currentUser = extractLoginUser(auth);
        if (currentUser != null && Objects.equals(currentUser.userId(), id)) {
            if (Integer.valueOf(0).equals(targetStatus)) {
                throw new IllegalArgumentException("禁止停用当前登录的管理员账号");
            }
            if (!ROLE_ADMIN.equalsIgnoreCase(targetRole)) {
                throw new IllegalArgumentException("禁止将当前登录的管理员账号降级为非管理员角色");
            }
        }

        boolean wasActiveAdmin = ROLE_ADMIN.equalsIgnoreCase(existing.getRole())
                && Integer.valueOf(1).equals(existing.getStatus());
        boolean willBeActiveAdmin = ROLE_ADMIN.equalsIgnoreCase(targetRole)
                && Integer.valueOf(1).equals(targetStatus);
        if (wasActiveAdmin && !willBeActiveAdmin && countOtherActiveAdmins(id) < 1) {
            throw new IllegalArgumentException("系统至少需保留 1 个启用中的系统管理员（ADMIN），无法停用或降级最后一个管理员");
        }

        existing.setRealName(targetRealName);
        existing.setRole(targetRole);
        existing.setStatus(targetStatus);
        userMapper.updateById(existing);
        if (userAuthCacheService != null) {
            userAuthCacheService.evict(id);
        }

        SysUser updated = userMapper.selectById(id);
        if (updated == null) {
            updated = existing;
        }

        writeAuditLog(auth, httpReq, "UPDATE_USER",
                String.format("更新用户 #%d %s（角色=%s，状态=%s）",
                        id,
                        updated.getUsername(),
                        updated.getRole(),
                        Integer.valueOf(1).equals(updated.getStatus()) ? "启用" : "停用"));
        return ApiResponse.ok(toVO(updated));
    }

    @Operation(summary = "重置用户密码", description = "校验新密码长度（>=6位）并使用 BCrypt 加密更新，同时写入审计日志")
    @PutMapping("/{id}/reset-password")
    public ApiResponse<Void> resetPassword(@PathVariable Long id,
                                           @RequestBody ResetPasswordRequest req,
                                           Authentication auth,
                                           HttpServletRequest httpReq) {
        SysUser existing = userMapper.selectById(id);
        if (existing == null) {
            return ApiResponse.fail(404, "用户不存在");
        }
        if (req == null || req.newPassword() == null || req.newPassword().isBlank() || req.newPassword().length() < 6) {
            throw new IllegalArgumentException("新密码长度不能少于 6 位");
        }

        existing.setPasswordHash(passwordEncoder.encode(req.newPassword()));
        userMapper.updateById(existing);

        writeAuditLog(auth, httpReq, "RESET_USER_PASSWORD",
                String.format("重置用户 #%d %s 的登录密码", id, existing.getUsername()));
        return ApiResponse.ok(null);
    }

    @Operation(summary = "删除系统用户", description = "禁止删除当前登录账号、内置 admin、最后一个启用管理员以及存在预测/预警业务关联的用户")
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id,
                                    Authentication auth,
                                    HttpServletRequest httpReq) {
        SysUser existing = userMapper.selectById(id);
        if (existing == null) {
            return ApiResponse.fail(404, "用户不存在");
        }

        JwtAuthFilter.LoginUser currentUser = extractLoginUser(auth);
        if (currentUser != null && Objects.equals(currentUser.userId(), id)) {
            throw new IllegalArgumentException("禁止删除当前登录用户账号");
        }

        if (existing.getUsername() != null && "admin".equalsIgnoreCase(existing.getUsername().trim())) {
            throw new IllegalArgumentException("禁止删除系统内置 admin 账号");
        }

        boolean isActiveAdmin = ROLE_ADMIN.equalsIgnoreCase(existing.getRole())
                && Integer.valueOf(1).equals(existing.getStatus());
        if (isActiveAdmin && countOtherActiveAdmins(id) < 1) {
            throw new IllegalArgumentException("系统至少需保留 1 个启用中的系统管理员（ADMIN），无法删除最后一个管理员");
        }

        Long taskCount = predictionTaskMapper.selectCount(
                new LambdaQueryWrapper<PredictionTask>().eq(PredictionTask::getUserId, id));
        Long alertCount = congestionAlertMapper.selectCount(
                new LambdaQueryWrapper<CongestionAlert>().eq(CongestionAlert::getHandlerId, id));
        if ((taskCount != null && taskCount > 0) || (alertCount != null && alertCount > 0)) {
            throw new IllegalArgumentException("该用户存在关联预测任务或预警处置记录，建议停用账号而非删除");
        }

        userMapper.deleteById(id);
        if (userAuthCacheService != null) {
            userAuthCacheService.evict(id);
        }
        writeAuditLog(auth, httpReq, "DELETE_USER",
                String.format("删除用户 #%d %s（角色=%s）", id, existing.getUsername(), existing.getRole()));
        return ApiResponse.ok(null);
    }

    private LambdaQueryWrapper<SysUser> buildUserQuery(String keyword, String role, Integer status) {
        LambdaQueryWrapper<SysUser> qw = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            qw.and(w -> w.like(SysUser::getUsername, kw).or().like(SysUser::getRealName, kw));
        }
        if (role != null && !role.isBlank()) {
            qw.eq(SysUser::getRole, role.trim().toUpperCase(Locale.ROOT));
        }
        if (status != null) {
            qw.eq(SysUser::getStatus, status);
        }
        return qw;
    }

    private String normalizeAndValidateRole(String role) {
        String normalized = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        if (!ROLE_ADMIN.equals(normalized) && !ROLE_DISPATCHER.equals(normalized)) {
            throw new IllegalArgumentException("角色仅允许 ADMIN 或 DISPATCHER");
        }
        return normalized;
    }

    private void validateStatus(Integer status) {
        if (status == null || (status != 0 && status != 1)) {
            throw new IllegalArgumentException("账号状态仅允许 0（停用）或 1（启用）");
        }
    }

    private long countOtherActiveAdmins(Long excludeUserId) {
        Long count = userMapper.selectCount(
                new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getRole, ROLE_ADMIN)
                        .eq(SysUser::getStatus, 1)
                        .ne(SysUser::getId, excludeUserId));
        return count != null ? count : 0L;
    }

    private JwtAuthFilter.LoginUser extractLoginUser(Authentication auth) {
        if (auth != null && auth.getPrincipal() instanceof JwtAuthFilter.LoginUser loginUser) {
            return loginUser;
        }
        return null;
    }

    private UserVO toVO(SysUser u) {
        return new UserVO(
                u.getId(),
                u.getUsername(),
                u.getRealName(),
                u.getRole(),
                u.getStatus(),
                u.getCreatedAt()
        );
    }

    private void writeAuditLog(Authentication auth, HttpServletRequest httpReq, String action, String target) {
        JwtAuthFilter.LoginUser user = extractLoginUser(auth);
        if (user == null) {
            return;
        }
        String safeTarget = target != null && target.length() > 100 ? target.substring(0, 100) : target;
        String clientIp = httpReq != null ? httpReq.getRemoteAddr() : "unknown";
        if (asyncAuditLogService != null) {
            asyncAuditLogService.recordAsync(user.userId(), action, safeTarget, clientIp);
            return;
        }
        if (auditLogMapper != null) {
            SysAuditLog log = new SysAuditLog();
            log.setUserId(user.userId());
            log.setAction(action);
            log.setTarget(safeTarget);
            log.setClientIp(clientIp);
            auditLogMapper.insert(log);
        }
    }
}
