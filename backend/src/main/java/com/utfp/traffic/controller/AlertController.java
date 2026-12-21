package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@Tag(name = "5. 拥堵预警与 DeepSeek AI 调度副驾驶", description = "预警工单查询、主动派单、DeepSeek SSE 疏导预案与处置闭环")
@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {
    private static final Logger log = LoggerFactory.getLogger(AlertController.class);

    private final CongestionAlertMapper alertMapper;
    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final SysUserMapper userMapper;
    private final DeepSeekClient deepSeekClient;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;

    public AlertController(CongestionAlertMapper alertMapper, RoadStationMapper stationMapper,
                           TrafficRecordMapper recordMapper, SysAuditLogMapper auditLogMapper,
                           SysUserMapper userMapper, DeepSeekClient deepSeekClient,
                           CacheAndLockService cacheAndLockService, AlertEventBus alertEventBus) {
        this.alertMapper = alertMapper;
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.auditLogMapper = auditLogMapper;
        this.userMapper = userMapper;
        this.deepSeekClient = deepSeekClient;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
    }

    @GetMapping
    public ApiResponse<?> list(@RequestParam(required = false) Integer status,
                               @RequestParam(required = false) Long stationId,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size) {
        LambdaQueryWrapper<CongestionAlert> qw = buildAlertQuery(status, stationId)
                .orderByAsc(CongestionAlert::getStatus)
                .orderByDesc(CongestionAlert::getCreatedAt);

        if (page == null && size == null) {
            List<CongestionAlert> alerts = alertMapper.selectList(qw);
            return ApiResponse.ok(enrichAlerts(alerts));
        }

        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        int offset = (safePage - 1) * safeSize;

        Long totalObj = alertMapper.selectCount(buildAlertQuery(status, stationId));
        long total = totalObj != null ? totalObj : 0L;
        List<CongestionAlert> alerts = alertMapper.selectList(qw.last("LIMIT " + offset + ", " + safeSize));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", enrichAlerts(alerts));
        result.put("total", total);
        result.put("page", safePage);
        result.put("size", safeSize);
        return ApiResponse.ok(result);
    }

    private LambdaQueryWrapper<CongestionAlert> buildAlertQuery(Integer status, Long stationId) {
        LambdaQueryWrapper<CongestionAlert> qw = new LambdaQueryWrapper<>();
        if (status != null) qw.eq(CongestionAlert::getStatus, status);
        if (stationId != null) qw.eq(CongestionAlert::getStationId, stationId);
        return qw;
    }

    private List<Map<String, Object>> enrichAlerts(List<CongestionAlert> alerts) {
        Map<Long, RoadStation> stMap = new HashMap<>();
        for (RoadStation s : stationMapper.selectList(null)) stMap.put(s.getId(), s);

        Map<Long, SysUser> userMap = new HashMap<>();
        for (SysUser u : userMapper.selectList(null)) userMap.put(u.getId(), u);

        List<Map<String, Object>> result = new ArrayList<>();
        for (CongestionAlert a : alerts) {
            RoadStation st = stMap.get(a.getStationId());
            SysUser handler = a.getHandlerId() != null ? userMap.get(a.getHandlerId()) : null;
            String handlerName = null;
            if (handler != null) {
                handlerName = (handler.getRealName() != null && !handler.getRealName().isBlank())
                        ? handler.getRealName()
                        : handler.getUsername();
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("stationId", a.getStationId());
            m.put("stationName", st != null ? st.getStationName() : "未知卡口");
            m.put("district", st != null ? st.getDistrict() : "");
            m.put("alertType", a.getAlertType());
            m.put("severity", a.getSeverity());
            m.put("message", a.getMessage());
            m.put("aiAdvice", a.getAiAdvice());
            m.put("status", a.getStatus());
            m.put("handlerId", a.getHandlerId());
            m.put("handlerName", handlerName);
            m.put("handleNote", a.getHandleNote());
            m.put("createdAt", a.getCreatedAt());
            m.put("handledAt", a.getHandledAt());
            result.add(m);
        }
        return result;
    }

    @PostMapping(value = "/{id}/ai-advice", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAiAdvice(@PathVariable Long id) {
        SseEmitter emitter = new SseEmitter(60_000L);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> {
            cancelled.set(true);
            emitter.complete();
        });
        emitter.onError(ex -> cancelled.set(true));

        CongestionAlert alert = alertMapper.selectById(id);
        if (alert == null) {
            emitter.completeWithError(new IllegalArgumentException("预警工单不存在"));
            return emitter;
        }
        RoadStation st = stationMapper.selectById(alert.getStationId());
        TrafficRecord latest = recordMapper.selectOne(new LambdaQueryWrapper<TrafficRecord>()
                .eq(TrafficRecord::getStationId, alert.getStationId())
                .orderByDesc(TrafficRecord::getRecordTime)
                .last("LIMIT 1"));

        int latestFlow = latest != null ? latest.getFlowCount() : (st != null ? st.getFlowThreshold() : 1200);
        double latestSpeed = latest != null ? latest.getAvgSpeed().doubleValue() : 22.0;
        String stationName = st != null ? st.getStationName() : "监测卡口";
        String district = st != null ? st.getDistrict() : "主城区";
        int threshold = st != null ? st.getFlowThreshold() : 1200;
        String nearbySummary = buildNearbySummary(st);

        CompletableFuture.runAsync(() -> {
            try {
                String fullAdvice = deepSeekClient.streamTrafficAdvice(
                        id, alert.getStationId(),
                        stationName, district, latestFlow, latestSpeed, threshold, alert.getMessage(),
                        nearbySummary,
                        chunk -> {
                            if (cancelled.get()) return;
                            try {
                                emitter.send(SseEmitter.event().name("chunk").data(Map.of("content", chunk)));
                            } catch (IOException | IllegalStateException e) {
                                cancelled.set(true);
                                log.debug("SSE client disconnected during chunk push for alert {}", id);
                            }
                        },
                        mode -> {
                            if (cancelled.get()) return;
                            try {
                                emitter.send(SseEmitter.event().name("meta").data(Map.of("mode", mode)));
                            } catch (IOException | IllegalStateException e) {
                                cancelled.set(true);
                                log.debug("SSE client disconnected during meta push for alert {}", id);
                            }
                        },
                        cancelled::get
                );

                if (cancelled.get()) {
                    return;
                }
                if (fullAdvice != null && !fullAdvice.isBlank()) {
                    alert.setAiAdvice(fullAdvice);
                    alertMapper.updateById(alert);
                }
                try {
                    emitter.send(SseEmitter.event().name("done").data(Map.of("alertId", id, "saved", true)));
                    emitter.complete();
                } catch (IOException | IllegalStateException e) {
                    cancelled.set(true);
                    log.debug("SSE client disconnected before done event for alert {}", id);
                }
            } catch (Exception ex) {
                if (!cancelled.get()) {
                    log.warn("SSE ai-advice stream failed for alert {}: {}", id, ex.getMessage());
                    try {
                        emitter.completeWithError(ex);
                    } catch (IllegalStateException ignored) {
                        // 连接已关闭
                    }
                }
            }
        });
        return emitter;
    }

    private String buildNearbySummary(RoadStation target) {
        if (target == null || target.getDistrict() == null || target.getDistrict().isBlank()) {
            return "";
        }
        List<RoadStation> siblings = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>()
                        .eq(RoadStation::getStatus, 1)
                        .eq(RoadStation::getDistrict, target.getDistrict())
                        .ne(RoadStation::getId, target.getId())
                        .orderByAsc(RoadStation::getId)
                        .last("LIMIT 6"));
        if (siblings.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (RoadStation sib : siblings) {
            TrafficRecord rec = recordMapper.selectOne(
                    new LambdaQueryWrapper<TrafficRecord>()
                            .eq(TrafficRecord::getStationId, sib.getId())
                            .orderByDesc(TrafficRecord::getRecordTime)
                            .last("LIMIT 1"));
            if (rec == null) continue;
            String state = switch (rec.getCongestionLevel() == null ? 0 : rec.getCongestionLevel()) {
                case 2 -> "拥堵";
                case 1 -> "缓行";
                default -> "畅通";
            };
            double spd = rec.getAvgSpeed() != null ? rec.getAvgSpeed().doubleValue() : 0.0;
            lines.add(String.format("%s（流量 %d 辆/h，均速 %.1f km/h，状态：%s）",
                    sib.getStationName(), rec.getFlowCount(), spd, state));
        }
        return String.join("\n", lines);
    }

    @GetMapping("/{id}/ai-chat/history")
    public ApiResponse<List<DeepSeekClient.ChatTurn>> aiChatHistory(@PathVariable Long id) {
        return ApiResponse.ok(deepSeekClient.getChatHistory(id));
    }

    @PostMapping(value = "/{id}/ai-chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAiChat(@PathVariable Long id, @Valid @RequestBody AiChatReq req) {
        SseEmitter emitter = new SseEmitter(60_000L);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> {
            cancelled.set(true);
            emitter.complete();
        });
        emitter.onError(ex -> cancelled.set(true));

        CongestionAlert alert = alertMapper.selectById(id);
        if (alert == null) {
            emitter.completeWithError(new IllegalArgumentException("预警工单不存在"));
            return emitter;
        }
        RoadStation st = stationMapper.selectById(alert.getStationId());
        TrafficRecord latest = recordMapper.selectOne(new LambdaQueryWrapper<TrafficRecord>()
                .eq(TrafficRecord::getStationId, alert.getStationId())
                .orderByDesc(TrafficRecord::getRecordTime)
                .last("LIMIT 1"));

        int latestFlow = latest != null ? latest.getFlowCount() : (st != null ? st.getFlowThreshold() : 1200);
        double latestSpeed = latest != null ? latest.getAvgSpeed().doubleValue() : 22.0;
        String stationName = st != null ? st.getStationName() : "监测卡口";
        String district = st != null ? st.getDistrict() : "主城区";
        int threshold = st != null ? st.getFlowThreshold() : 1200;

        CompletableFuture.runAsync(() -> {
            try {
                deepSeekClient.streamFollowUpChat(
                        id, alert.getStationId(), stationName, district, latestFlow, latestSpeed, threshold,
                        alert.getAiAdvice(), req.question(),
                        chunk -> {
                            if (cancelled.get()) return;
                            try {
                                emitter.send(SseEmitter.event().name("chunk").data(Map.of("content", chunk)));
                            } catch (IOException | IllegalStateException e) {
                                cancelled.set(true);
                            }
                        },
                        mode -> {
                            if (cancelled.get()) return;
                            try {
                                emitter.send(SseEmitter.event().name("meta").data(Map.of("mode", mode)));
                            } catch (IOException | IllegalStateException e) {
                                cancelled.set(true);
                            }
                        },
                        cancelled::get
                );
                if (!cancelled.get()) {
                    emitter.send(SseEmitter.event().name("done").data(Map.of("alertId", id)));
                    emitter.complete();
                }
            } catch (Exception ex) {
                if (!cancelled.get()) {
                    try { emitter.completeWithError(ex); } catch (IllegalStateException ignored) {}
                }
            }
        });
        return emitter;
    }

    @PostMapping("/dispatch")
    public ApiResponse<Map<String, Object>> dispatch(@Valid @RequestBody DispatchAlertReq req,
                                                     Authentication auth,
                                                     HttpServletRequest httpReq) {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) return ApiResponse.fail(404, "目标卡口不存在");

        String lockKey = "utfp:lock:alert-dispatch:" + station.getId();
        String lockOwner = UUID.randomUUID().toString();
        if (!cacheAndLockService.tryLock(lockKey, lockOwner, Duration.ofSeconds(5))) {
            return ApiResponse.fail(429, "该卡口正在处理派单请求，请稍后重试");
        }
        try {
            int threshold = station.getFlowThreshold() != null ? station.getFlowThreshold() : 1200;
            int peakFlow = req.peakFlow() != null ? req.peakFlow() : threshold + 1;
            int severity = peakFlow > threshold * 1.2 ? 2 : 1;
            String modelLabel = (req.modelName() == null || req.modelName().isBlank()) ? "MLP_NN" : req.modelName();
            String timeLabel = (req.peakTime() == null || req.peakTime().isBlank()) ? "近期时段" : req.peakTime();
            String msg = (req.message() != null && !req.message().isBlank())
                    ? req.message()
                    : String.format("%s 预测 %s 流量峰值将达 %d 辆/h，超出警戒阈值 %d 辆/h（调度员主动派单）。",
                            modelLabel, timeLabel, peakFlow, threshold);

            boolean forceCreate = Boolean.TRUE.equals(req.forceCreate());
            if (!forceCreate) {
                CongestionAlert existing = alertMapper.selectOne(
                        new LambdaQueryWrapper<CongestionAlert>()
                                .eq(CongestionAlert::getStationId, station.getId())
                                .eq(CongestionAlert::getAlertType, "PREDICTED")
                                .eq(CongestionAlert::getStatus, 0)
                                .orderByDesc(CongestionAlert::getCreatedAt)
                                .last("LIMIT 1"));
                if (existing != null) {
                    Map<String, Object> dupResp = new LinkedHashMap<>();
                    dupResp.put("created", false);
                    dupResp.put("duplicateDetected", true);
                    dupResp.put("existingAlert", existing);
                    return ApiResponse.ok(dupResp);
                }
            }

            CongestionAlert created = new CongestionAlert();
            created.setStationId(station.getId());
            created.setPredictionId(req.predictionId());
            created.setAlertType("PREDICTED");
            created.setSeverity(severity);
            created.setMessage(msg);
            created.setStatus(0);
            alertMapper.insert(created);

            cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
            alertEventBus.publishAlertEvent("ALERT_CREATED", created.getId(), station.getId(), station.getStationName(), msg);

            JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
            SysAuditLog audit = new SysAuditLog();
            audit.setUserId(user.userId());
            audit.setAction(forceCreate ? "FORCE_DISPATCH_ALERT" : "DISPATCH_ALERT");
            audit.setTarget((forceCreate ? "确认重复并创建前瞻预警 #" : "主动派发前瞻预警 #") + created.getId() + " (" + station.getStationName() + ")");
            audit.setClientIp(httpReq.getRemoteAddr());
            auditLogMapper.insert(audit);

            Map<String, Object> okResp = new LinkedHashMap<>();
            okResp.put("created", true);
            okResp.put("duplicateDetected", false);
            okResp.put("alert", created);
            return ApiResponse.ok(okResp);
        } finally {
            cacheAndLockService.unlock(lockKey, lockOwner);
        }
    }

    @PutMapping("/{id}/handle")
    public ApiResponse<CongestionAlert> handle(@PathVariable Long id,
                                               @Valid @RequestBody HandleAlertReq req,
                                               Authentication auth,
                                               HttpServletRequest httpReq) {
        CongestionAlert alert = alertMapper.selectById(id);
        if (alert == null) return ApiResponse.fail(404, "预警工单不存在");

        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        alert.setStatus(1);
        alert.setHandlerId(user.userId());
        alert.setHandleNote(req.handleNote());
        alert.setHandledAt(LocalDateTime.now());
        alertMapper.updateById(alert);
        cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
        RoadStation st = stationMapper.selectById(alert.getStationId());
        alertEventBus.publishAlertEvent("ALERT_HANDLED", alert.getId(), alert.getStationId(),
                st != null ? st.getStationName() : "", "工单已完结：" + req.handleNote());

        SysAuditLog log = new SysAuditLog();
        log.setUserId(user.userId());
        log.setAction("HANDLE_ALERT");
        log.setTarget("完结预警工单 #" + id);
        log.setClientIp(httpReq.getRemoteAddr());
        auditLogMapper.insert(log);

        return ApiResponse.ok(alert);
    }

    public record DispatchAlertReq(
            @jakarta.validation.constraints.NotNull Long stationId,
            Long predictionId,
            Integer peakFlow,
            String peakTime,
            String modelName,
            String message,
            Boolean forceCreate
    ) {}

    public record AiChatReq(@NotBlank String question) {}

    public record HandleAlertReq(@NotBlank String handleNote) {}
}
