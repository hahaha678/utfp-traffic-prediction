package com.utfp.traffic.vo.user;

public record LogoutVO(
        boolean revoked,
        String cacheMode
) {
    public static LogoutVO from(boolean revoked, String cacheMode) {
        return new LogoutVO(revoked, cacheMode);
    }
}
