package com.utfp.traffic.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.StompWebSocketEndpointRegistration;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityConfigTest {
    private static final String TEST_SECRET = "UTFP_Security_Config_Test_Secret_Key_At_Least_32_Bytes!";

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    SecurityAutoConfiguration.class,
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class))
            .withUserConfiguration(TestSecurityBeansConfig.class, SecurityConfig.class, DummyEndpointsController.class);

    @Test
    void parseAllowedOriginsSupportsSingleWildcardMultipleTrimmedAndEmptyFallback() {
        assertEquals(List.of("*"), SecurityConfig.parseAllowedOrigins("*"));
        assertEquals(
                List.of("https://traffic.example.com", "https://admin.example.com"),
                SecurityConfig.parseAllowedOrigins(" https://traffic.example.com , https://admin.example.com , ")
        );
        assertEquals(
                List.of("https://traffic.example.com"),
                SecurityConfig.parseAllowedOrigins("https://traffic.example.com, https://traffic.example.com")
        );
        assertEquals(List.of(SecurityConfig.SAFE_FALLBACK_ORIGIN), SecurityConfig.parseAllowedOrigins(""));
        assertEquals(List.of(SecurityConfig.SAFE_FALLBACK_ORIGIN), SecurityConfig.parseAllowedOrigins("   ,  , "));
        assertEquals(List.of(SecurityConfig.SAFE_FALLBACK_ORIGIN), SecurityConfig.parseAllowedOrigins(null));
    }

    @Test
    void corsConfigurationSourceUsesConfiguredAllowedOrigins() {
        SecurityConfig config = new SecurityConfig(
                new JwtAuthFilter(new JwtUtil(TEST_SECRET, 24), createLocalCache()),
                new ObjectMapper(),
                " https://traffic.example.com , https://admin.example.com ",
                false
        );

        CorsConfigurationSource source = config.corsConfigurationSource();
        CorsConfiguration cors = source.getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/health"));

        assertNotNull(cors);
        assertEquals(
                List.of("https://traffic.example.com", "https://admin.example.com"),
                cors.getAllowedOriginPatterns()
        );
        assertEquals(Boolean.TRUE, cors.getAllowCredentials());
    }

    @Test
    void legacyTwoArgConstructorKeepsWildcardCorsDefault() {
        SecurityConfig config = new SecurityConfig(
                new JwtAuthFilter(new JwtUtil(TEST_SECRET, 24), createLocalCache()),
                new ObjectMapper()
        );
        CorsConfiguration cors = config.corsConfigurationSource()
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/health"));

        assertNotNull(cors);
        assertEquals(List.of("*"), cors.getAllowedOriginPatterns());
    }

    @Test
    void webSocketConfigUsesParsedAllowedOriginsForStompEndpoint() {
        WebSocketConfig wsConfig = new WebSocketConfig(
                new JwtUtil(TEST_SECRET, 24),
                createLocalCache(),
                null,
                null,
                " https://traffic.example.com , https://ops.example.com "
        );

        StompEndpointRegistry registry = mock(StompEndpointRegistry.class);
        StompWebSocketEndpointRegistration registration = mock(StompWebSocketEndpointRegistration.class);
        when(registry.addEndpoint("/ws")).thenReturn(registration);
        when(registration.setAllowedOriginPatterns(any(String[].class))).thenReturn(registration);

        wsConfig.registerStompEndpoints(registry);

        verify(registry).addEndpoint("/ws");
        verify(registration).setAllowedOriginPatterns("https://traffic.example.com", "https://ops.example.com");
    }

    @Test
    void allowsAnonymousSwaggerAndOpenApiWhenDocsPublicEnabledIsTrue() {
        contextRunner
                .withPropertyValues(
                        "utfp.docs.public-enabled=true",
                        "utfp.cors.allowed-origins=https://traffic.example.com"
                )
                .run(context -> {
                    Filter securityFilter = context.getBean("springSecurityFilterChain", Filter.class);
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
                            .addFilters(securityFilter)
                            .build();

                    mockMvc.perform(get("/swagger-ui.html")).andExpect(status().isOk());
                    mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
                    mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
                    mockMvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk());
                    mockMvc.perform(get("/api/v1/health")).andExpect(status().isOk());
                });
    }

    @Test
    void blocksAnonymousSwaggerAndOpenApiWhenDocsPublicEnabledIsFalse() {
        contextRunner
                .withPropertyValues(
                        "utfp.docs.public-enabled=false",
                        "utfp.cors.allowed-origins=https://traffic.example.com"
                )
                .run(context -> {
                    Filter securityFilter = context.getBean("springSecurityFilterChain", Filter.class);
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
                            .addFilters(securityFilter)
                            .build();

                    mockMvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
                    mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isUnauthorized());
                    mockMvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
                    mockMvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isUnauthorized());
                    mockMvc.perform(get("/v3/api-docs.yaml")).andExpect(status().isUnauthorized());
                    mockMvc.perform(get("/api/v1/health")).andExpect(status().isOk());
                });
    }

    @Test
    void applicationAndProdYamlContainExpectedSecurityBaselineDefaults() {
        YamlPropertiesFactoryBean devYaml = new YamlPropertiesFactoryBean();
        devYaml.setResources(new ClassPathResource("application.yml"));
        Properties devProps = devYaml.getObject();
        assertNotNull(devProps);
        assertEquals("${CORS_ALLOWED_ORIGINS:*}", devProps.getProperty("utfp.cors.allowed-origins"));
        assertEquals("true", devProps.getProperty("utfp.init.seed-default-users"));
        assertEquals("true", devProps.getProperty("utfp.docs.public-enabled"));
        assertEquals("false", devProps.getProperty("utfp.security.reject-default-jwt-secret"));

        YamlPropertiesFactoryBean prodYaml = new YamlPropertiesFactoryBean();
        prodYaml.setResources(new ClassPathResource("application-prod.yml"));
        Properties prodProps = prodYaml.getObject();
        assertNotNull(prodProps);
        assertEquals("${CORS_ALLOWED_ORIGINS:https://localhost}", prodProps.getProperty("utfp.cors.allowed-origins"));
        assertEquals("false", prodProps.getProperty("utfp.init.seed-default-users"));
        assertEquals("false", prodProps.getProperty("utfp.docs.public-enabled"));
        assertEquals("true", prodProps.getProperty("utfp.security.reject-default-jwt-secret"));
        assertEquals("false", prodProps.getProperty("springdoc.api-docs.enabled"));
        assertEquals("false", prodProps.getProperty("springdoc.swagger-ui.enabled"));
    }

    private static CacheAndLockService createLocalCache() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        return new CacheAndLockService(emptyProvider, false);
    }

    @Configuration
    static class TestSecurityBeansConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        JwtAuthFilter jwtAuthFilter() {
            return new JwtAuthFilter(new JwtUtil(TEST_SECRET, 24), createLocalCache());
        }
    }

    @RestController
    static class DummyEndpointsController {
        @GetMapping("/swagger-ui.html")
        String swaggerHtml() { return "swagger"; }

        @GetMapping("/swagger-ui/index.html")
        String swaggerIndex() { return "swagger-index"; }

        @GetMapping("/v3/api-docs")
        String apiDocs() { return "{}"; }

        @GetMapping("/v3/api-docs/swagger-config")
        String swaggerConfig() { return "{}"; }

        @GetMapping("/v3/api-docs.yaml")
        String apiDocsYaml() { return "openapi: 3.0.1"; }

        @GetMapping("/api/v1/health")
        String health() { return "ok"; }
    }
}
