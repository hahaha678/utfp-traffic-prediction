package com.utfp.traffic.vo.user;

import com.utfp.traffic.entity.SysUser;

import java.time.LocalDateTime;

public record UserVO(
        Long id,
        String username,
        String realName,
        String role,
        Integer status,
        LocalDateTime createdAt
) {
    public static UserVO from(SysUser user) {
        if (user == null) {
            return null;
        }
        return new UserVO(
                user.getId(),
                user.getUsername(),
                user.getRealName(),
                user.getRole(),
                user.getStatus(),
                user.getCreatedAt()
        );
    }
}
