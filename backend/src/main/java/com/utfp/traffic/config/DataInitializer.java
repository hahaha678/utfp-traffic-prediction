package com.utfp.traffic.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动自动确保默认演示账号的 BCrypt 密码可用，并幂等补齐高并发所需表结构列：
 *   admin / admin123 (ADMIN)
 *   dispatcher / 123456 (DISPATCHER)
 */
@Component
public class DataInitializer implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);

    private final SysUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JdbcTemplate jdbcTemplate;

    public DataInitializer(SysUserMapper userMapper, PasswordEncoder passwordEncoder) {
        this(userMapper, passwordEncoder, null);
    }

    @Autowired
    public DataInitializer(SysUserMapper userMapper,
                           PasswordEncoder passwordEncoder,
                           ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jdbcTemplate = jdbcTemplateProvider != null ? jdbcTemplateProvider.getIfAvailable() : null;
    }

    @Override
    public void run(String... args) {
        ensureAlertVersionColumn();
        ensureUser("admin", "admin123", "张明（系统管理员）", "ADMIN");
        ensureUser("dispatcher", "123456", "李华（交管调度员）", "DISPATCHER");
    }

    void ensureAlertVersionColumn() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'congestion_alert' "
                            + "AND COLUMN_NAME = 'version'",
                    Integer.class);
            if (count != null && count == 0) {
                jdbcTemplate.execute("ALTER TABLE congestion_alert ADD COLUMN version INT NOT NULL DEFAULT 0");
                log.info("自动迁移完成：已为 congestion_alert 表新增乐观锁列 version");
            }
        } catch (Exception ex) {
            log.warn("检查或迁移 congestion_alert.version 列失败（可手动执行 sql/migrations/v1.5_high_concurrency.sql）: {}",
                    ex.getMessage());
        }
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
                && user.getPasswordHash().contains("N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy")) {
            user.setPasswordHash(passwordEncoder.encode(rawPwd));
            userMapper.updateById(user);
        }
    }
}
