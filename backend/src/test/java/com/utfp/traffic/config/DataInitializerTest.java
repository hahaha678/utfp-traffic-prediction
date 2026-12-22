package com.utfp.traffic.config;

import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DataInitializerTest {

    @Mock
    private SysUserMapper userMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Test
    void createsDefaultAdminAndDispatcherWhenMissing() {
        when(userMapper.selectOne(any())).thenReturn(null);
        when(passwordEncoder.encode("admin123")).thenReturn("$2a$10$encodedAdmin");
        when(passwordEncoder.encode("123456")).thenReturn("$2a$10$encodedDispatcher");

        DataInitializer initializer = new DataInitializer(userMapper, passwordEncoder);
        initializer.run();

        ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper, times(2)).insert(captor.capture());
        verify(userMapper, never()).updateById(any(SysUser.class));

        List<SysUser> inserted = captor.getAllValues();
        SysUser admin = inserted.get(0);
        assertEquals("admin", admin.getUsername());
        assertEquals("$2a$10$encodedAdmin", admin.getPasswordHash());
        assertEquals("ADMIN", admin.getRole());
        assertEquals(1, admin.getStatus());

        SysUser dispatcher = inserted.get(1);
        assertEquals("dispatcher", dispatcher.getUsername());
        assertEquals("$2a$10$encodedDispatcher", dispatcher.getPasswordHash());
        assertEquals("DISPATCHER", dispatcher.getRole());
        assertEquals(1, dispatcher.getStatus());
    }

    @Test
    void repairsLegacyPlaceholderHashAndPreservesValidUsers() {
        SysUser adminWithPlaceholder = new SysUser();
        adminWithPlaceholder.setId(1L);
        adminWithPlaceholder.setUsername("admin");
        adminWithPlaceholder.setPasswordHash("$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy");

        SysUser validDispatcher = new SysUser();
        validDispatcher.setId(2L);
        validDispatcher.setUsername("dispatcher");
        validDispatcher.setPasswordHash("$2a$10$validCustomHash");

        when(userMapper.selectOne(any())).thenReturn(adminWithPlaceholder, validDispatcher);
        when(passwordEncoder.matches("admin123", adminWithPlaceholder.getPasswordHash())).thenReturn(false);
        when(passwordEncoder.matches("123456", validDispatcher.getPasswordHash())).thenReturn(true);
        when(passwordEncoder.encode("admin123")).thenReturn("$2a$10$repairedAdmin");

        DataInitializer initializer = new DataInitializer(userMapper, passwordEncoder);
        initializer.run();

        verify(userMapper, never()).insert(any(SysUser.class));
        ArgumentCaptor<SysUser> updatedCaptor = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper, times(1)).updateById(updatedCaptor.capture());
        assertEquals("admin", updatedCaptor.getValue().getUsername());
        assertEquals("$2a$10$repairedAdmin", updatedCaptor.getValue().getPasswordHash());
    }

    @Test
    void skipsSeedingDefaultUsersWhenDisabled() {
        DataInitializer initializer = new DataInitializer(userMapper, passwordEncoder, false);
        initializer.run();

        verifyNoInteractions(userMapper, passwordEncoder);
    }

    @Test
    void createsDefaultUsersWhenSeedDefaultUsersExplicitlyEnabled() {
        when(userMapper.selectOne(any())).thenReturn(null);
        when(passwordEncoder.encode("admin123")).thenReturn("$2a$10$encodedAdmin");
        when(passwordEncoder.encode("123456")).thenReturn("$2a$10$encodedDispatcher");

        DataInitializer initializer = new DataInitializer(userMapper, passwordEncoder, true);
        initializer.run();

        verify(userMapper, times(2)).insert(any(SysUser.class));
    }
}
