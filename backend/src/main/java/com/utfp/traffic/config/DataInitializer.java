package com.utfp.traffic.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动自动确保默认演示账号的 BCrypt 密码可用：
 *   admin / admin123 (ADMIN)
 *   dispatcher / 123456 (DISPATCHER)
 *
 * <p>表结构初始化与增量迁移（含 {@code congestion_alert.version} 乐观锁列）统一由 Flyway
 * ({@code db/migration/V1__init_schema.sql}、{@code V2__add_alert_version.sql}) 负责管理。</p>
 */
@Component
public class DataInitializer implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);
    private static final String LEGACY_PLACEHOLDER_HASH_FRAGMENT =
            "N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final SysUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final boolean seedDefaultUsers;

    public DataInitializer(SysUserMapper userMapper, PasswordEncoder passwordEncoder) {
        this(userMapper, passwordEncoder, true);
    }

    @Autowired
    public DataInitializer(
            SysUserMapper userMapper,
            PasswordEncoder passwordEncoder,
            @Value("${utfp.init.seed-default-users:true}") boolean seedDefaultUsers) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.seedDefaultUsers = seedDefaultUsers;
    }

    @Override
    public void run(String... args) {
        if (!seedDefaultUsers) {
            log.info("默认演示账号自动初始化已关闭（utfp.init.seed-default-users=false），跳过创建默认账号 admin/dispatcher");
            return;
        }
        ensureUser("admin", "admin123", "张明（系统管理员）", "ADMIN");
        ensureUser("dispatcher", "123456", "李华（交管调度员）", "DISPATCHER");
    }

    private void ensureUser(String username, String rawPwd, String realName, String role) {
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        if (user == null) {
            SysUser created = new SysUser();
            created.setUsername(username);
            created.setPasswordHash(passwordEncoder.encode(rawPwd));
            created.setRealName(realName);
            created.setRole(role);
            created.setStatus(1);
            userMapper.insert(created);
        } else if (!passwordEncoder.matches(rawPwd, user.getPasswordHash())
                && user.getPasswordHash() != null
                && user.getPasswordHash().contains(LEGACY_PLACEHOLDER_HASH_FRAGMENT)) {
            user.setPasswordHash(passwordEncoder.encode(rawPwd));
            userMapper.updateById(user);
        }
    }
}
