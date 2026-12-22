package com.utfp.traffic.infra;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AuditLogAspectTest {

    record CapturedAudit(Long userId, String action, String target, String clientIp) {}

    private List<CapturedAudit> captured;
    private DummyAuditTarget proxy;

    @BeforeEach
    void setUp() {
        captured = new ArrayList<>();
        AsyncAuditLogService recordingService = new AsyncAuditLogService(null) {
            @Override
            public void recordAsync(Long userId, String action, String target, String clientIp) {
                captured.add(new CapturedAudit(userId, action, target, clientIp));
            }
        };

        AuditLogAspect aspect = new AuditLogAspect(recordingService);
        AspectJProxyFactory factory = new AspectJProxyFactory(new DummyAuditTarget());
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        proxy = factory.getProxy();

        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private void bindSecurityAndRequest(Long userId, String remoteAddr) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        new JwtAuthFilter.LoginUser(userId, "user" + userId, "ADMIN"),
                        null,
                        List.of()
                )
        );
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/test");
        req.setRemoteAddr(remoteAddr);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @Test
    void orderIsAfterRateLimitAndIdempotent() {
        Order order = AuditLogAspect.class.getAnnotation(Order.class);
        assertNotNull(order);
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 30, order.value());
    }

    @Test
    void recordsAuditOnSuccessfulApiResponseWithSpelParamsAndResult() {
        bindSecurityAndRequest(7L, "10.0.0.8");

        ApiResponse<String> resp = proxy.updateItem(42L, "经十路卡口");
        assertEquals(200, resp.getCode());

        assertEquals(1, captured.size());
        CapturedAudit entry = captured.get(0);
        assertEquals(7L, entry.userId());
        assertEquals("UPDATE_ITEM", entry.action());
        assertEquals("更新 #42 经十路卡口 -> OK-42", entry.target());
        assertEquals("10.0.0.8", entry.clientIp());
    }

    @Test
    void supportsPositionalSpelTemplateLiteralAndTruncatesTargetTo100Chars() {
        bindSecurityAndRequest(3L, "192.168.1.9");

        proxy.positionalSpel("station-9", "ignored");
        proxy.plainTextTarget();
        proxy.longTarget("X".repeat(150));

        assertEquals(3, captured.size());
        assertEquals("p0=station-9", captured.get(0).target());
        assertEquals("启动交通流量模拟器", captured.get(1).target());
        assertEquals(100, captured.get(2).target().length());
        assertEquals("X".repeat(100), captured.get(2).target());
    }

    @Test
    void skipsAuditWhenMethodThrowsOrReturnsNon2xxApiResponse() {
        bindSecurityAndRequest(1L, "127.0.0.1");

        assertThrows(IllegalArgumentException.class, () -> proxy.failingThrow());
        assertEquals(404, proxy.failingApiResponse(404).getCode());
        assertEquals(500, proxy.failingApiResponse(500).getCode());
        assertEquals(199, proxy.failingApiResponse(199).getCode());

        assertTrue(captured.isEmpty(), "Failed requests must not emit audit logs");
    }

    @Test
    void handlesResponseEntity2xxAndSkipsNon2xx() {
        bindSecurityAndRequest(2L, "127.0.0.1");

        ResponseEntity<byte[]> okResp = proxy.exportReport(true);
        ResponseEntity<byte[]> errResp = proxy.exportReport(false);

        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, errResp.getStatusCode());
        assertEquals(1, captured.size());
        assertEquals("EXPORT_REPORT", captured.get(0).action());
    }

    @Test
    void evaluatesSpelConditionToSkipDuplicateBranch() {
        bindSecurityAndRequest(5L, "127.0.0.1");

        proxy.conditionalAction(false);
        assertTrue(captured.isEmpty(), "condition==false must skip audit");

        proxy.conditionalAction(true);
        assertEquals(1, captured.size());
        assertEquals("CONDITIONAL_DISPATCH", captured.get(0).action());
    }

    @Test
    void fallsBackToMethodArgsWhenThreadLocalsAreEmpty() {
        Authentication auth = new UsernamePasswordAuthenticationToken(
                new JwtAuthFilter.LoginUser(99L, "admin", "ADMIN"), null, List.of());
        MockHttpServletRequest req = new MockHttpServletRequest("DELETE", "/api/v1/users/10");
        req.setRemoteAddr("10.20.30.40");

        ApiResponse<Void> resp = proxy.withMethodAuthAndRequest(10L, auth, req);
        assertEquals(200, resp.getCode());
        assertEquals(1, captured.size());
        assertEquals(99L, captured.get(0).userId());
        assertEquals("10.20.30.40", captured.get(0).clientIp());
        assertEquals("删除 #10", captured.get(0).target());
    }

    static class DummyAuditTarget {

        @AuditLog(action = "UPDATE_ITEM", target = "'更新 #' + #id + ' ' + #name + ' -> ' + #result.data")
        public ApiResponse<String> updateItem(Long id, String name) {
            return ApiResponse.ok("OK-" + id);
        }

        @AuditLog(action = "POS_SPEL", target = "'p0=' + #p0")
        public ApiResponse<Void> positionalSpel(String code, String extra) {
            return ApiResponse.ok(null);
        }

        @AuditLog(action = "START_SIMULATOR", target = "启动交通流量模拟器")
        public ApiResponse<Void> plainTextTarget() {
            return ApiResponse.ok(null);
        }

        @AuditLog(action = "LONG_TARGET", target = "#a0")
        public ApiResponse<Void> longTarget(String payload) {
            return ApiResponse.ok(null);
        }

        @AuditLog(action = "SHOULD_NOT_LOG", target = "'never'")
        public ApiResponse<Void> failingThrow() {
            throw new IllegalArgumentException("invalid input");
        }

        @AuditLog(action = "SHOULD_NOT_LOG", target = "'never'")
        public ApiResponse<Void> failingApiResponse(int statusCode) {
            return ApiResponse.fail(statusCode, "failed");
        }

        @AuditLog(action = "EXPORT_REPORT", target = "'导出交通流量报表'")
        public ResponseEntity<byte[]> exportReport(boolean ok) {
            if (!ok) {
                return ResponseEntity.badRequest().build();
            }
            return ResponseEntity.ok(new byte[]{1, 2, 3});
        }

        @AuditLog(action = "CONDITIONAL_DISPATCH",
                target = "'派单 created=' + #result.data['created']",
                condition = "#result.data['created'] == true")
        public ApiResponse<Map<String, Object>> conditionalAction(boolean created) {
            return ApiResponse.ok(Map.of("created", created));
        }

        @AuditLog(action = "DELETE_ITEM", target = "'删除 #' + #id")
        public ApiResponse<Void> withMethodAuthAndRequest(Long id, Authentication auth, HttpServletRequest req) {
            return ApiResponse.ok(null);
        }
    }
}
