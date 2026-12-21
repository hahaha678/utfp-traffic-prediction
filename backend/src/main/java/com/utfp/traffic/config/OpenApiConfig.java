package com.utfp.traffic.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI utfpOpenAPI() {
        final String schemeName = "BearerJWT";
        return new OpenAPI()
                .info(new Info()
                        .title("城市交通流量监测与短时预测系统 (UTFP) API")
                        .description("Spring Boot 3.4 + Spring AI 1.0 (DeepSeek) + Redis/Caffeine + Resilience4j + WebSocket 业务后端交互式接口文档。请先调用 POST /api/v1/auth/login 获取 token，然后点击右上角 Authorize 按钮填入 token 即可在线调试全部受保护接口。")
                        .version("v1.2.0")
                        .contact(new Contact().name("UTFP 开发团队")))
                .addSecurityItem(new SecurityRequirement().addList(schemeName))
                .components(new Components()
                        .addSecuritySchemes(schemeName, new SecurityScheme()
                                .name(schemeName)
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("直接粘贴登录接口返回的 token 字符串（无需手动加 Bearer 前缀）")));
    }
}
