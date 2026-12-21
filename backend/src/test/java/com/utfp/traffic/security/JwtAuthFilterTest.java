package com.utfp.traffic.security;

import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.SysUserMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JwtAuthFilterTest {
    private static final String SECRET = "UTFP_Jwt_Filter_Test_Secret_Key_At_Least_32_Bytes!";

    private JwtUtil jwtUtil;
    private CacheAndLockService cacheAndLockService;
    private SysUserMapper userMapper;
    private JwtAuthFilter filter;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        jwtUtil = new JwtUtil(SECRET, 24);
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);
        userMapper = mock(SysUserMapper.class);
        filter = new JwtAuthFilter(jwtUtil, cacheAndLockService, userMapper);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void disabledUserWithValidJwtIsRejectedImmediately() throws Exception {
        String token = jwtUtil.generateToken(2L, "dispatcher", "DISPATCHER");
        SysUser disabled = new SysUser();
        disabled.setId(2L);
        disabled.setUsername("dispatcher");
        disabled.setRole("DISPATCHER");
        disabled.setStatus(0);
        when(userMapper.selectById(2L)).thenReturn(disabled);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(chain, times(1)).doFilter(req, resp);
    }

    @Test
    void activeUserSyncsLatestRoleFromDatabase() throws Exception {
        String token = jwtUtil.generateToken(2L, "dispatcher", "DISPATCHER");
        SysUser promoted = new SysUser();
        promoted.setId(2L);
        promoted.setUsername("dispatcher");
        promoted.setRole("ADMIN");
        promoted.setStatus(1);
        when(userMapper.selectById(2L)).thenReturn(promoted);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        JwtAuthFilter.LoginUser principal = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        assertEquals("ADMIN", principal.role());
        assertTrue(auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())));
    }
}
