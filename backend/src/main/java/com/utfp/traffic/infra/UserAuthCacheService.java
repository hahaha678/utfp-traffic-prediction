package com.utfp.traffic.infra;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * JWT / WebSocket 鉴权零查库缓存服务：
 * - 缓存轻量用户快照 {userId, username, role, status}，TTL 5 分钟；
 * - 不存在的用户写入 "NULL" 哨兵缓存 30 秒，防止缓存穿透；
 * - 用户新增/修改/删除时调用 evict(userId) 立即驱逐。
 */
@Service
public class UserAuthCacheService {
    private static final Logger log = LoggerFactory.getLogger(UserAuthCacheService.class);
    public static final String KEY_PREFIX = "utfp:auth:user:";
    public static final String NULL_SENTINEL = "NULL";
    public static final Duration USER_TTL = Duration.ofMinutes(5);
    public static final Duration NULL_TTL = Duration.ofSeconds(30);

    private final CacheAndLockService cacheAndLockService;
    private final SysUserMapper userMapper;
    private final ObjectMapper objectMapper;

    public UserAuthCacheService(CacheAndLockService cacheAndLockService, SysUserMapper userMapper) {
        this(cacheAndLockService, userMapper, new ObjectMapper());
    }

    @Autowired
    public UserAuthCacheService(CacheAndLockService cacheAndLockService,
                                SysUserMapper userMapper,
                                ObjectMapper objectMapper) {
        this.cacheAndLockService = cacheAndLockService;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public UserAuthSnapshot getUserAuth(Long userId) {
        if (userId == null) {
            return null;
        }
        String key = cacheKey(userId);
        String cached = cacheAndLockService.getCache(key);
        if (NULL_SENTINEL.equals(cached)) {
            return null;
        }
        if (cached != null) {
            try {
                return objectMapper.readValue(cached, UserAuthSnapshot.class);
            } catch (Exception ex) {
                log.debug("反序列化用户鉴权缓存失败，回源数据库重建 (userId={}): {}", userId, ex.getMessage());
            }
        }

        if (userMapper == null) {
            return null;
        }
        SysUser dbUser = userMapper.selectById(userId);
        if (dbUser == null) {
            cacheAndLockService.putCache(key, NULL_SENTINEL, NULL_TTL);
            return null;
        }

        UserAuthSnapshot snapshot = new UserAuthSnapshot(
                dbUser.getId(),
                dbUser.getUsername(),
                dbUser.getRole(),
                dbUser.getStatus()
        );
        try {
            cacheAndLockService.putCache(key, objectMapper.writeValueAsString(snapshot), USER_TTL);
        } catch (Exception ex) {
            log.warn("写入用户鉴权缓存失败 (userId={}): {}", userId, ex.getMessage());
        }
        return snapshot;
    }

    public void evict(Long userId) {
        if (userId == null) {
            return;
        }
        cacheAndLockService.evictCache(cacheKey(userId));
    }

    public static String cacheKey(Long userId) {
        return KEY_PREFIX + userId;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UserAuthSnapshot(Long userId, String username, String role, Integer status) {
        @JsonIgnore
        public boolean isActive() {
            return Integer.valueOf(1).equals(status);
        }
    }
}
