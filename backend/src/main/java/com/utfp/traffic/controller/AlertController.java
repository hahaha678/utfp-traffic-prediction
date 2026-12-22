package com.utfp.traffic.controller;

import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.alert.AiChatRequest;
import com.utfp.traffic.dto.alert.DispatchAlertRequest;
import com.utfp.traffic.dto.alert.HandleAlertRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AlertService;
import com.utfp.traffic.vo.alert.DispatchAlertVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@Tag(name = "5. 拥堵预警与 DeepSeek AI 调度副驾驶", description = "预警工单查询、主动派单、DeepSeek SSE 疏导预案与处置闭环")
@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    private final AlertService alertService;

    public AlertController(AlertService alertService) {
        this.alertService = alertService;
    }

    // 同时接受无尾斜杠与尾斜杠路径，兼容经 Nginx/其他代理可能产生的尾斜杠请求形式
    @GetMapping({"", "/"})
    public ApiResponse<?> list(@RequestParam(required = false) Integer status,
                               @RequestParam(required = false) Long stationId,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size) {
        if (page == null && size == null) {
            return ApiResponse.ok(alertService.listAll(status, stationId));
        }
        return ApiResponse.ok(alertService.listPaged(status, stationId, page, size));
    }

    @PostMapping(value = "/{id}/ai-advice", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAiAdvice(@PathVariable Long id) {
        return alertService.streamAiAdvice(id);
    }

    @GetMapping("/{id}/ai-chat/history")
    public ApiResponse<List<DeepSeekClient.ChatTurn>> aiChatHistory(@PathVariable Long id) {
        return ApiResponse.ok(alertService.getAiChatHistory(id));
    }

    @PostMapping(value = "/{id}/ai-chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAiChat(@PathVariable Long id, @Valid @RequestBody AiChatRequest req) {
        return alertService.streamAiChat(id, req);
    }

    @Idempotent
    @AuditLog(
            action = "DISPATCH_ALERT",
            target = "(#req.forceCreate() == true ? '确认重复并创建前瞻预警 #' : '主动派发前瞻预警 #') + #result.data.alert().getId() + '（卡口 #' + #req.stationId() + '）'",
            condition = "#result.data != null && #result.data.created()"
    )
    @PostMapping("/dispatch")
    public ApiResponse<DispatchAlertVO> dispatch(@Valid @RequestBody DispatchAlertRequest req) {
        AlertService.DispatchResult res = alertService.dispatch(req);
        if (!res.isSuccess()) {
            return ApiResponse.fail(res.errorCode(), res.errorMessage());
        }
        return ApiResponse.ok(res.payload());
    }

    @Idempotent
    @AuditLog(action = "HANDLE_ALERT", target = "'完结预警工单 #' + #id")
    @PutMapping("/{id}/handle")
    public ApiResponse<CongestionAlert> handle(@PathVariable Long id,
                                               @Valid @RequestBody HandleAlertRequest req,
                                               Authentication auth) {
        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        CongestionAlert handled = alertService.handleAlert(id, req, user.userId());
        if (handled == null) {
            return ApiResponse.fail(404, "预警工单不存在");
        }
        return ApiResponse.ok(handled);
    }
}
