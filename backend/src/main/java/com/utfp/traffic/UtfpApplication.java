package com.utfp.traffic;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

@SpringBootApplication(exclude = { UserDetailsServiceAutoConfiguration.class })
@MapperScan("com.utfp.traffic.mapper")
public class UtfpApplication {
    public static void main(String[] args) {
        SpringApplication.run(UtfpApplication.class, args);
    }
}
