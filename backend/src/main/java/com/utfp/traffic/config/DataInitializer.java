package com.utfp.traffic.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动自动确保默认演示账号的 BCrypt 密码可用：
 *   admin / admin123 (ADMIN)
 *   dispatcher / 123456 (DISPATCHER)
 */
@Component
public class DataInitializer implements CommandLineRunner {
    private final SysUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;

    public DataInitializer(SysUserMapper userMapper, PasswordEncoder passwordEncoder) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(String... args) {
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
                && user.getPasswordHash().contains("N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy")) {
            user.setPasswordHash(passwordEncoder.encode(rawPwd));
            userMapper.updateById(user);
        }
    }
}
