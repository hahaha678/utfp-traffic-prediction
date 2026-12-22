package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.user.CreateUserRequest;
import com.utfp.traffic.dto.user.ResetPasswordRequest;
import com.utfp.traffic.dto.user.UpdateUserRequest;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.UserService;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.user.UserVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@Tag(name = "9. 用户与角色管理（仅 ADMIN）", description = "系统账号的查询、新增、编辑、启停、密码重置与安全删除")
@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('ADMIN')")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @Operation(summary = "分页查询用户列表", description = "支持按用户名或真实姓名关键字、角色、状态筛选，按 ID 升序分页返回脱敏用户信息")
    @GetMapping
    public ApiResponse<PageResult<UserVO>> list(@RequestParam(required = false) String keyword,
                                                @RequestParam(required = false) String role,
                                                @RequestParam(required = false) Integer status,
                                                @RequestParam(required = false, defaultValue = "1") Integer page,
                                                @RequestParam(required = false, defaultValue = "10") Integer size) {
        return ApiResponse.ok(userService.listUsers(keyword, role, status, page, size));
    }

    @Operation(summary = "新增系统用户", description = "校验用户名唯一性与密码长度，使用 BCrypt 加密入库并写入审计日志")
    @Idempotent
    @AuditLog(
            action = "CREATE_USER",
            target = "'新增用户 #' + (#result.data.id() != null ? #result.data.id() : 0) + ' ' + #result.data.username() + '（角色=' + #result.data.role() + '，状态=' + (#result.data.status() == 1 ? '启用' : '停用') + '）'"
    )
    @PostMapping
    public ApiResponse<UserVO> create(@RequestBody CreateUserRequest req) {
        return ApiResponse.ok(userService.createUser(req));
    }

    @Operation(summary = "编辑用户信息", description = "支持局部更新真实姓名、角色与状态，内置当前管理员自保护与唯一启用管理员保护")
    @AuditLog(
            action = "UPDATE_USER",
            target = "'更新用户 #' + #id + ' ' + #result.data.username() + '（角色=' + #result.data.role() + '，状态=' + (#result.data.status() == 1 ? '启用' : '停用') + '）'"
    )
    @PutMapping("/{id}")
    public ApiResponse<UserVO> update(@PathVariable Long id,
                                      @RequestBody UpdateUserRequest req,
                                      Authentication auth) {
        UserVO updated = userService.updateUser(id, req, extractUserId(auth));
        if (updated == null) {
            return ApiResponse.fail(404, "用户不存在");
        }
        return ApiResponse.ok(updated);
    }

    @Operation(summary = "重置用户密码", description = "校验新密码长度（>=6位）并使用 BCrypt 加密更新，同时写入审计日志")
    @AuditLog(
            action = "RESET_USER_PASSWORD",
            target = "'重置用户 #' + #id + ' 的登录密码'"
    )
    @PutMapping("/{id}/reset-password")
    public ApiResponse<Void> resetPassword(@PathVariable Long id,
                                           @RequestBody ResetPasswordRequest req) {
        if (!userService.resetPassword(id, req)) {
            return ApiResponse.fail(404, "用户不存在");
        }
        return ApiResponse.ok(null);
    }

    @Operation(summary = "删除系统用户", description = "禁止删除当前登录账号、内置 admin、最后一个启用管理员以及存在预测/预警业务关联的用户")
    @AuditLog(
            action = "DELETE_USER",
            target = "'删除用户 #' + #id"
    )
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id, Authentication auth) {
        if (!userService.deleteUser(id, extractUserId(auth))) {
            return ApiResponse.fail(404, "用户不存在");
        }
        return ApiResponse.ok(null);
    }

    private Long extractUserId(Authentication auth) {
        if (auth != null && auth.getPrincipal() instanceof JwtAuthFilter.LoginUser loginUser) {
            return loginUser.userId();
        }
        return null;
    }
}
