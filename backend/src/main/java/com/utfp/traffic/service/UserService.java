package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.dto.user.CreateUserRequest;
import com.utfp.traffic.dto.user.ResetPasswordRequest;
import com.utfp.traffic.dto.user.UpdateUserRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.PredictionTask;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.user.UserVO;
import org.springframework.lang.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collections;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

@Service
public class UserService {
    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_DISPATCHER = "DISPATCHER";

    private final SysUserMapper userMapper;
    private final PredictionTaskMapper predictionTaskMapper;
    private final CongestionAlertMapper congestionAlertMapper;
    private final PasswordEncoder passwordEncoder;
    private final UserAuthCacheService userAuthCacheService;
    private final TransactionTemplate transactionTemplate;

    public UserService(SysUserMapper userMapper,
                       PredictionTaskMapper predictionTaskMapper,
                       CongestionAlertMapper congestionAlertMapper,
                       PasswordEncoder passwordEncoder,
                       @Nullable UserAuthCacheService userAuthCacheService,
                       @Nullable TransactionTemplate transactionTemplate) {
        this.userMapper = userMapper;
        this.predictionTaskMapper = predictionTaskMapper;
        this.congestionAlertMapper = congestionAlertMapper;
        this.passwordEncoder = passwordEncoder;
        this.userAuthCacheService = userAuthCacheService;
        this.transactionTemplate = transactionTemplate;
    }

    public PageResult<UserVO> listUsers(String keyword, String role, Integer status, Integer page, Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        Page<SysUser> pageData = userMapper.selectPage(
                new Page<>(safePage, safeSize),
                buildUserQuery(keyword, role, status).orderByAsc(SysUser::getId));
        if (pageData == null) {
            return PageResult.of(Collections.emptyList(), 0L, safePage, safeSize);
        }
        return PageResult.from(pageData, UserVO::from);
    }

    public UserVO createUser(CreateUserRequest req) {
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

        SysUser saved = executeInTransaction(() -> {
            Long dupCount = userMapper.selectCount(
                    new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
            if (dupCount != null && dupCount > 0) {
                throw new IllegalArgumentException("用户名已存在: " + username);
            }
            SysUser user = new SysUser();
            user.setUsername(username);
            user.setPasswordHash(passwordEncoder.encode(req.password()));
            user.setRealName(realName);
            user.setRole(role);
            user.setStatus(status);
            userMapper.insert(user);

            SysUser reloaded = user.getId() != null ? userMapper.selectById(user.getId()) : null;
            return reloaded != null ? reloaded : user;
        });

        // 事务提交后再驱逐鉴权缓存（清除可能存在的 NULL 哨兵）
        if (userAuthCacheService != null && saved.getId() != null) {
            userAuthCacheService.evict(saved.getId());
        }
        return UserVO.from(saved);
    }

    public UserVO updateUser(Long id, UpdateUserRequest req, Long currentUserId) {
        if (req == null) {
            throw new IllegalArgumentException("请求参数不能为空");
        }

        SysUser updated = executeInTransaction(() -> {
            SysUser existing = userMapper.selectById(id);
            if (existing == null) {
                return null;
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

            if (currentUserId != null && Objects.equals(currentUserId, id)) {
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

            SysUser reloaded = userMapper.selectById(id);
            return reloaded != null ? reloaded : existing;
        });

        if (updated == null) {
            return null;
        }
        if (userAuthCacheService != null) {
            userAuthCacheService.evict(id);
        }
        return UserVO.from(updated);
    }

    public boolean resetPassword(Long id, ResetPasswordRequest req) {
        return Boolean.TRUE.equals(executeInTransaction(() -> {
            SysUser existing = userMapper.selectById(id);
            if (existing == null) {
                return false;
            }
            if (req == null || req.newPassword() == null || req.newPassword().isBlank() || req.newPassword().length() < 6) {
                throw new IllegalArgumentException("新密码长度不能少于 6 位");
            }
            existing.setPasswordHash(passwordEncoder.encode(req.newPassword()));
            userMapper.updateById(existing);
            return true;
        }));
    }

    public boolean deleteUser(Long id, Long currentUserId) {
        boolean deleted = Boolean.TRUE.equals(executeInTransaction(() -> {
            SysUser existing = userMapper.selectById(id);
            if (existing == null) {
                return false;
            }
            if (currentUserId != null && Objects.equals(currentUserId, id)) {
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
            return true;
        }));

        if (deleted && userAuthCacheService != null) {
            userAuthCacheService.evict(id);
        }
        return deleted;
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

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }
}
