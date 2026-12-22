package com.utfp.traffic.dto.user;

public record CreateUserRequest(
        String username,
        String password,
        String realName,
        String role,
        Integer status
) {}
