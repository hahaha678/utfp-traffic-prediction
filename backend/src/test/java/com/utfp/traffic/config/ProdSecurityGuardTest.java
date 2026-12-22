package com.utfp.traffic.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class ProdSecurityGuardTest {
    private static final String STRONG_SECRET =
            "Prod_Unique_Random_Jwt_Secret_Key_For_UTFP_2026_Strong_64Bytes!!";

    @Test
    void allowsDefaultSecretWhenGuardDisabledAndNotProdProfile() {
        MockEnvironment env = new MockEnvironment();
        ProdSecurityGuard guard = new ProdSecurityGuard(
                env, false, ProdSecurityGuard.DEFAULT_JWT_SECRET, "*");

        assertDoesNotThrow(guard::afterPropertiesSet);
    }

    @Test
    void rejectsDefaultSecretWhenEnforcementFlagEnabled() {
        MockEnvironment env = new MockEnvironment();
        ProdSecurityGuard guard = new ProdSecurityGuard(
                env, true, ProdSecurityGuard.DEFAULT_JWT_SECRET, "https://traffic.example.com");

        IllegalStateException ex = assertThrows(IllegalStateException.class, guard::afterPropertiesSet);
        assertTrue(ex.getMessage().contains("默认演示"));
    }

    @Test
    void rejectsDefaultSecretWhenProdProfileActiveEvenIfFlagFalse() {
        MockEnvironment env = new MockEnvironment().withProperty("spring.profiles.active", "prod");
        env.setActiveProfiles("prod");
        ProdSecurityGuard guard = new ProdSecurityGuard(
                env, false, ProdSecurityGuard.DEFAULT_JWT_SECRET, "https://traffic.example.com");

        assertThrows(IllegalStateException.class, guard::afterPropertiesSet);
    }

    @Test
    void rejectsNullOrBlankSecretWhenEnforcementEnabled() {
        MockEnvironment env = new MockEnvironment();
        ProdSecurityGuard nullGuard = new ProdSecurityGuard(env, true, null, "https://traffic.example.com");
        ProdSecurityGuard blankGuard = new ProdSecurityGuard(env, true, "   ", "https://traffic.example.com");

        assertThrows(IllegalStateException.class, nullGuard::afterPropertiesSet);
        assertThrows(IllegalStateException.class, blankGuard::afterPropertiesSet);
    }

    @Test
    void rejectsShortSecretWhenEnforcementEnabled() {
        MockEnvironment env = new MockEnvironment();
        String thirtyOneBytes = "1234567890123456789012345678901";
        assertEquals(31, thirtyOneBytes.length());
        ProdSecurityGuard guard = new ProdSecurityGuard(env, true, thirtyOneBytes, "https://traffic.example.com");

        IllegalStateException ex = assertThrows(IllegalStateException.class, guard::afterPropertiesSet);
        assertTrue(ex.getMessage().contains("32"));
    }

    @Test
    void allowsStrongSecretAndExplicitCorsWhitelistWithoutWildcardWarning() {
        Logger logger = (Logger) LoggerFactory.getLogger(ProdSecurityGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockEnvironment env = new MockEnvironment();
            env.setActiveProfiles("prod");
            ProdSecurityGuard guard = new ProdSecurityGuard(
                    env, true, STRONG_SECRET, "https://traffic.example.com,https://admin.example.com");

            assertDoesNotThrow(guard::afterPropertiesSet);
            assertTrue(appender.list.stream().noneMatch(e -> e.getLevel() == Level.WARN));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void logsWarningWhenWildcardCorsOriginUsedInProduction() {
        Logger logger = (Logger) LoggerFactory.getLogger(ProdSecurityGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockEnvironment env = new MockEnvironment();
            env.setActiveProfiles("prod");
            ProdSecurityGuard guard = new ProdSecurityGuard(env, true, STRONG_SECRET, "*");

            assertDoesNotThrow(guard::afterPropertiesSet);
            assertTrue(appender.list.stream().anyMatch(
                    e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("通配符")));
        } finally {
            logger.detachAppender(appender);
        }
    }
}
