package com.utfp.traffic.vo.user;

import com.utfp.traffic.entity.SysUser;

public record AuthUserVO(
        Long id,
        String username,
        String realName,
        String role
) {
    public static AuthUserVO from(SysUser user) {
        if (user == null) {
            return null;
        }
        return new AuthUserVO(
                user.getId(),
                user.getUsername(),
                user.getRealName(),
                user.getRole()
        );
    }
}
