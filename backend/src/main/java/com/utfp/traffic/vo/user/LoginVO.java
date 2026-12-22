package com.utfp.traffic.vo.user;

import com.utfp.traffic.entity.SysUser;

public record LoginVO(
        String token,
        AuthUserVO user
) {
    public static LoginVO from(String token, SysUser user) {
        return new LoginVO(token, AuthUserVO.from(user));
    }
}
