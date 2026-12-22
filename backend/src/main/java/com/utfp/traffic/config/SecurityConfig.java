package com.utfp.traffic.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.security.JwtAuthFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {
    public static final String DEFAULT_ALLOWED_ORIGINS = "*";
    public static final String SAFE_FALLBACK_ORIGIN = "https://localhost";

    private final JwtAuthFilter jwtAuthFilter;
    private final ObjectMapper objectMapper;
    private final List<String> allowedOriginPatterns;
    private final boolean docsPublicEnabled;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, ObjectMapper objectMapper) {
        this(jwtAuthFilter, objectMapper, DEFAULT_ALLOWED_ORIGINS, true);
    }

    @Autowired
    public SecurityConfig(
            JwtAuthFilter jwtAuthFilter,
            ObjectMapper objectMapper,
            @Value("${utfp.cors.allowed-origins:*}") String allowedOrigins,
            @Value("${utfp.docs.public-enabled:true}") boolean docsPublicEnabled) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.objectMapper = objectMapper;
        this.allowedOriginPatterns = parseAllowedOrigins(allowedOrigins);
        this.docsPublicEnabled = docsPublicEnabled;
    }

    public static List<String> parseAllowedOrigins(String rawAllowedOrigins) {
        if (rawAllowedOrigins == null || rawAllowedOrigins.isBlank()) {
            return List.of(SAFE_FALLBACK_ORIGIN);
        }
        List<String> origins = Arrays.stream(rawAllowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return origins.isEmpty() ? List.of(SAFE_FALLBACK_ORIGIN) : origins;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(Customizer.withDefaults())
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> {
                auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                    .requestMatchers(
                            "/api/v1/auth/login",
                            "/api/v1/health",
                            "/ws/**",
                            "/actuator/health",
                            "/actuator/info",
                            "/actuator/circuitbreakers",
                            "/actuator/ratelimiters"
                    ).permitAll();
                if (docsPublicEnabled) {
                    auth.requestMatchers(
                            "/swagger-ui.html",
                            "/swagger-ui/**",
                            "/v3/api-docs",
                            "/v3/api-docs/**",
                            "/v3/api-docs.yaml"
                    ).permitAll();
                }
                auth.requestMatchers(
                        "/actuator/prometheus",
                        "/actuator/metrics/**"
                ).hasRole("ADMIN")
                .requestMatchers("/api/v1/system/observability").authenticated()
                .anyRequest().authenticated();
            })
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, resp, e) ->
                        writeErrorJson(resp, HttpServletResponse.SC_UNAUTHORIZED, "未登录或登录令牌已过期"))
                .accessDeniedHandler((req, resp, e) ->
                        writeErrorJson(resp, HttpServletResponse.SC_FORBIDDEN, "权限不足，无法执行该操作"))
            )
            .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration cfg = new CorsConfiguration();
        cfg.setAllowedOriginPatterns(allowedOriginPatterns);
        cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cfg.setAllowedHeaders(List.of("*"));
        cfg.setExposedHeaders(List.of("Retry-After", "X-Trace-Id"));
        cfg.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);
        return source;
    }

    private void writeErrorJson(HttpServletResponse resp, int status, String message) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write(objectMapper.writeValueAsString(ApiResponse.fail(status, message)));
    }
}
