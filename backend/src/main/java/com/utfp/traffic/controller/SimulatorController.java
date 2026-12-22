package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.service.TrafficSimulatorService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "10. 模拟实时采集引擎", description = "城市路网交通流量流式模拟采集启停、单步推演与模拟数据精准清理")
@RestController
@RequestMapping("/api/v1/simulator")
public class SimulatorController {
    private final TrafficSimulatorService simulatorService;

    @Autowired
    public SimulatorController(TrafficSimulatorService simulatorService) {
        this.simulatorService = simulatorService;
    }

    public SimulatorController(TrafficSimulatorService simulatorService, SysAuditLogMapper auditLogMapper) {
        this(simulatorService);
    }

    @Operation(summary = "查询模拟实时采集引擎状态", description = "返回当前运行状态、采集间隔、执行轮次、累计写入量、追踪模拟数据量与虚拟时刻")
    @GetMapping("/status")
    public ApiResponse<TrafficSimulatorService.SimulatorStatus> status() {
        return ApiResponse.ok(simulatorService.getStatus());
    }

    @Operation(summary = "启动模拟实时采集引擎", description = "按指定间隔（2~60 秒，默认 5 秒）定时推进全网启用卡口交通数据，支持运行中平滑更新配置")
    @AuditLog(
            action = "START_SIMULATOR",
            target = "'启动模拟采集引擎（间隔 ' + #result.data.intervalSeconds() + 's，自动预警=' + #result.data.generateAlerts() + '）'"
    )
    @PostMapping("/start")
    public ApiResponse<TrafficSimulatorService.SimulatorStatus> start(
            @RequestBody(required = false) StartSimulatorReq req,
            Authentication auth,
            HttpServletRequest httpReq) {
        Integer interval = req != null ? req.intervalSeconds() : null;
        Boolean generateAlerts = req != null ? req.generateAlerts() : null;
        TrafficSimulatorService.SimulatorStatus status = simulatorService.start(interval, generateAlerts);
        return ApiResponse.ok(status);
    }

    @Operation(summary = "停止模拟实时采集引擎", description = "暂停后台模拟采集任务，保留已追踪的模拟数据统计以便后续继续或重置")
    @AuditLog(
            action = "STOP_SIMULATOR",
            target = "'停止模拟采集引擎（已执行 ' + #result.data.ticksExecuted() + ' 轮，累计写入 ' + #result.data.totalRecordsInserted() + ' 条）'"
    )
    @PostMapping("/stop")
    public ApiResponse<TrafficSimulatorService.SimulatorStatus> stop(
            Authentication auth,
            HttpServletRequest httpReq) {
        TrafficSimulatorService.SimulatorStatus status = simulatorService.stop();
        return ApiResponse.ok(status);
    }

    @Operation(summary = "单步推进模拟采集（+15 分钟）", description = "立即为全部启用卡口生成下一 15 分钟时间片交通记录并刷新大屏缓存与 WebSocket 推送")
    @AuditLog(
            action = "STEP_SIMULATOR",
            target = "'单步模拟采集 ' + (#result.data.virtualTime() != null ? #result.data.virtualTime() : '-') + '（新增 ' + #result.data.recordsInserted() + ' 条记录，' + #result.data.alertsCreated() + ' 条预警）'"
    )
    @PostMapping("/step")
    public ApiResponse<TrafficSimulatorService.StepResult> step(
            @RequestBody(required = false) StepSimulatorReq req,
            Authentication auth,
            HttpServletRequest httpReq) {
        Boolean generateAlerts = req != null ? req.generateAlerts() : null;
        TrafficSimulatorService.StepResult result = simulatorService.stepOnce(generateAlerts);
        return ApiResponse.ok(result);
    }

    @Operation(summary = "重置并清理模拟产生的数据", description = "先停止定时任务，精准删除本次模拟追踪到的预警工单与交通记录，不动初始种子与手动导入 CSV 数据")
    @AuditLog(
            action = "RESET_SIMULATOR",
            target = "'重置模拟数据（删除 ' + #result.data.deletedRecords() + ' 条模拟记录，' + #result.data.deletedAlerts() + ' 条模拟预警）'"
    )
    @PostMapping("/reset")
    public ApiResponse<TrafficSimulatorService.ResetResult> reset(
            Authentication auth,
            HttpServletRequest httpReq) {
        TrafficSimulatorService.ResetResult result = simulatorService.resetSimulatedData();
        return ApiResponse.ok(result);
    }

    public record StartSimulatorReq(Integer intervalSeconds, Boolean generateAlerts) {}

    public record StepSimulatorReq(Boolean generateAlerts) {}
}
