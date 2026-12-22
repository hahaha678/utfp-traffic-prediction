package com.utfp.traffic.dto.user;

public record UpdateUserRequest(
        String realName,
        String role,
        Integer status
) {}
