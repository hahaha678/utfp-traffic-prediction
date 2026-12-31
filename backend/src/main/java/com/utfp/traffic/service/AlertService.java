package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ConflictException;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.dto.alert.AiChatRequest;
import com.utfp.traffic.dto.alert.DispatchAlertRequest;
import com.utfp.traffic.dto.alert.HandleAlertRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.alert.AlertSseEventVO;
import com.utfp.traffic.vo.alert.AlertVO;
import com.utfp.traffic.vo.alert.DispatchAlertVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Service
public class AlertService {
    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final CongestionAlertMapper alertMapper;
    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final SysUserMapper userMapper;
    private final DeepSeekClient deepSeekClient;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final ThreadPoolTaskExecutor aiSseExecutor;
    private final TransactionTemplate transactionTemplate;

    public AlertService(CongestionAlertMapper alertMapper,
                        RoadStationMapper stationMapper,
                        TrafficRecordMapper recordMapper,
                        SysUserMapper userMapper,
                        DeepSeekClient deepSeekClient,
                        CacheAndLockService cacheAndLockService,
                        AlertEventBus alertEventBus,
                        @Qualifier(ThreadPoolConfig.AI_SSE_EXECUTOR) @Nullable ThreadPoolTaskExecutor aiSseExecutor,
                        @Nullable TransactionTemplate transactionTemplate) {
        this.alertMapper = alertMapper;
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.userMapper = userMapper;
        this.deepSeekClient = deepSeekClient;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.aiSseExecutor = aiSseExecutor;
        this.transactionTemplate = transactionTemplate;
    }

    public List<AlertVO> listAll(Integer status, Long stationId) {
        LambdaQueryWrapper<CongestionAlert> qw = buildAlertQuery(status, stationId)
                .orderByAsc(CongestionAlert::getStatus)
                .orderByDesc(CongestionAlert::getCreatedAt);
        List<CongestionAlert> alerts = alertMapper.selectList(qw);
        if (alerts == null || alerts.isEmpty()) {
            return Collections.emptyList();
        }
        EnrichContext ctx = loadEnrichContext(alerts);
        List<AlertVO> result = new ArrayList<>(alerts.size());
        for (CongestionAlert alert : alerts) {
            result.add(toAlertVO(alert, ctx));
        }
        return result;
    }

    public PageResult<AlertVO> listPaged(Integer status, Long stationId, Integer page, Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        LambdaQueryWrapper<CongestionAlert> qw = buildAlertQuery(status, stationId)
                .orderByAsc(CongestionAlert::getStatus)
                .orderByDesc(CongestionAlert::getCreatedAt);
        Page<CongestionAlert> pageData = alertMapper.selectPage(new Page<>(safePage, safeSize), qw);
        if (pageData == null) {
            return PageResult.of(Collections.emptyList(), 0L, safePage, safeSize);
        }
        EnrichContext ctx = loadEnrichContext(pageData.getRecords());
        return PageResult.from(pageData, alert -> toAlertVO(alert, ctx));
    }

    protected SseEmitter createSseEmitter() {
        return new SseEmitter(60_000L);
    }

    public SseEmitter streamAiAdvice(Long id) {
        SseEmitter emitter = createSseEmitter();
        AtomicBoolean cancelled = registerSseLifecycle(emitter);

        CongestionAlert alert = alertMapper.selectById(id);
        if (alert == null) {
            emitter.completeWithError(new IllegalArgumentException("预警工单不存在"));
            return emitter;
        }
        RoadStation st = stationMapper.selectById(alert.getStationId());
        TrafficRecord latest = findLatestRecord(alert.getStationId());

        int latestFlow = (latest != null && latest.getFlowCount() != null)
                ? latest.getFlowCount()
                : (st != null && st.getFlowThreshold() != null ? st.getFlowThreshold() : 1200);
        double latestSpeed = (latest != null && latest.getAvgSpeed() != null)
                ? latest.getAvgSpeed().doubleValue()
                : 22.0;
        String stationName = st != null ? st.getStationName() : "监测卡口";
        String district = st != null ? st.getDistrict() : "主城区";
        int threshold = (st != null && st.getFlowThreshold() != null) ? st.getFlowThreshold() : 1200;
        String nearbySummary = buildNearbySummary(st);

        executeSseTask(emitter, id, true, cancelled, () -> {
            try {
                String fullAdvice = deepSeekClient.streamTrafficAdvice(
                        id, alert.getStationId(),
                        stationName, district, latestFlow, latestSpeed, threshold, alert.getMessage(),
                        nearbySummary,
                        chunk -> sendEvent(emitter, cancelled, "chunk", AlertSseEventVO.Chunk.from(chunk), id),
                        mode -> sendEvent(emitter, cancelled, "meta", AlertSseEventVO.Meta.from(mode), id),
                        cancelled::get
                );

                if (cancelled.get()) {
                    return;
                }
                if (fullAdvice != null && !fullAdvice.isBlank()) {
                    alertMapper.update(null, new LambdaUpdateWrapper<CongestionAlert>()
                            .eq(CongestionAlert::getId, id)
                            .set(CongestionAlert::getAiAdvice, fullAdvice));
                }
                try {
                    emitter.send(SseEmitter.event().name("done").data(AlertSseEventVO.Done.adviceSaved(id)));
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

    public List<DeepSeekClient.ChatTurn> getAiChatHistory(Long id) {
        return deepSeekClient.getChatHistory(id);
    }

    public SseEmitter streamAiChat(Long id, AiChatRequest req) {
        SseEmitter emitter = createSseEmitter();
        AtomicBoolean cancelled = registerSseLifecycle(emitter);

        CongestionAlert alert = alertMapper.selectById(id);
        if (alert == null) {
            emitter.completeWithError(new IllegalArgumentException("预警工单不存在"));
            return emitter;
        }
        RoadStation st = stationMapper.selectById(alert.getStationId());
        TrafficRecord latest = findLatestRecord(alert.getStationId());

        int latestFlow = (latest != null && latest.getFlowCount() != null)
                ? latest.getFlowCount()
                : (st != null && st.getFlowThreshold() != null ? st.getFlowThreshold() : 1200);
        double latestSpeed = (latest != null && latest.getAvgSpeed() != null)
                ? latest.getAvgSpeed().doubleValue()
                : 22.0;
        String stationName = st != null ? st.getStationName() : "监测卡口";
        String district = st != null ? st.getDistrict() : "主城区";
        int threshold = (st != null && st.getFlowThreshold() != null) ? st.getFlowThreshold() : 1200;

        executeSseTask(emitter, id, false, cancelled, () -> {
            try {
                deepSeekClient.streamFollowUpChat(
                        id, alert.getStationId(), stationName, district, latestFlow, latestSpeed, threshold,
                        alert.getAiAdvice(), req.question(),
                        chunk -> sendEvent(emitter, cancelled, "chunk", AlertSseEventVO.Chunk.from(chunk), id),
                        mode -> sendEvent(emitter, cancelled, "meta", AlertSseEventVO.Meta.from(mode), id),
                        cancelled::get
                );
                if (!cancelled.get()) {
                    emitter.send(SseEmitter.event().name("done").data(AlertSseEventVO.Done.chatCompleted(id)));
                    emitter.complete();
                }
            } catch (Exception ex) {
                if (!cancelled.get()) {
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

    public DispatchResult dispatch(DispatchAlertRequest req) {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) {
            return DispatchResult.fail(404, "目标卡口不存在");
        }

        String lockKey = "utfp:lock:alert-dispatch:" + station.getId();
        String lockOwner = UUID.randomUUID().toString();
        if (!cacheAndLockService.tryLock(lockKey, lockOwner, Duration.ofSeconds(5))) {
            return DispatchResult.fail(429, "该卡口正在处理派单请求，请稍后重试");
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

            // 仅将查重与插入放在数据库事务内；缓存驱逐与事件广播严格置于事务提交之后
            DispatchAlertVO payload = executeInTransaction(() -> {
                if (!forceCreate) {
                    Page<CongestionAlert> existingPage = alertMapper.selectPage(
                            Page.of(1, 1, false),
                            new LambdaQueryWrapper<CongestionAlert>()
                                    .eq(CongestionAlert::getStationId, station.getId())
                                    .eq(CongestionAlert::getAlertType, "PREDICTED")
                                    .eq(CongestionAlert::getStatus, 0)
                                    .orderByDesc(CongestionAlert::getCreatedAt));
                    CongestionAlert existing = firstRecord(existingPage);
                    if (existing != null) {
                        return DispatchAlertVO.duplicate(existing);
                    }
                }

                CongestionAlert created = new CongestionAlert();
                created.setStationId(station.getId());
                created.setPredictionId(req.predictionId());
                created.setAlertType("PREDICTED");
                created.setSeverity(severity);
                created.setMessage(msg);
                created.setStatus(0);
                created.setVersion(0);
                alertMapper.insert(created);
                return DispatchAlertVO.created(created);
            });

            if (payload.created() && payload.alert() != null) {
                cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
                alertEventBus.publishAlertEvent(
                        "ALERT_CREATED", payload.alert().getId(), station.getId(), station.getStationName(), msg);
            }
            return DispatchResult.ok(payload);
        } finally {
            cacheAndLockService.unlock(lockKey, lockOwner);
        }
    }

    public CongestionAlert handleAlert(Long id, HandleAlertRequest req, Long handlerUserId) {
        // 仅将乐观锁 CAS 更新放在数据库事务内；缓存驱逐与 WebSocket/Redis 广播严格置于事务提交之后
        CongestionAlert handled = executeInTransaction(() -> {
            CongestionAlert alert = alertMapper.selectById(id);
            if (alert == null) {
                return null;
            }
            int expectedVersion = req.version() != null
                    ? req.version()
                    : (alert.getVersion() != null ? alert.getVersion() : 0);
            LocalDateTime handledAt = LocalDateTime.now();
            int affected = alertMapper.handleAlertOptimistic(
                    id, handlerUserId, req.handleNote(), handledAt, expectedVersion);
            if (affected == 0) {
                throw new ConflictException("该预警工单已被他人处置或状态已变更，请刷新后重试");
            }
            alert.setStatus(1);
            alert.setHandlerId(handlerUserId);
            alert.setHandleNote(req.handleNote());
            alert.setHandledAt(handledAt);
            alert.setVersion(expectedVersion + 1);
            return alert;
        });

        if (handled == null) {
            return null;
        }

        cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
        RoadStation st = stationMapper.selectById(handled.getStationId());
        String rawNote = req.handleNote() != null ? req.handleNote().trim() : "";
        String notePreview = rawNote.length() > 120 ? rawNote.substring(0, 120) + "..." : rawNote;
        alertEventBus.publishAlertEvent(
                "ALERT_HANDLED", handled.getId(), handled.getStationId(),
                st != null ? st.getStationName() : "", "工单已完结：" + notePreview);
        return handled;
    }

    private LambdaQueryWrapper<CongestionAlert> buildAlertQuery(Integer status, Long stationId) {
        LambdaQueryWrapper<CongestionAlert> qw = new LambdaQueryWrapper<>();
        if (status != null) {
            qw.eq(CongestionAlert::getStatus, status);
        }
        if (stationId != null) {
            qw.eq(CongestionAlert::getStationId, stationId);
        }
        return qw;
    }

    private EnrichContext loadEnrichContext(List<CongestionAlert> alerts) {
        if (alerts == null || alerts.isEmpty()) {
            return new EnrichContext(Collections.emptyMap(), Collections.emptyMap());
        }
        Set<Long> stationIds = new HashSet<>();
        Set<Long> handlerIds = new HashSet<>();
        for (CongestionAlert a : alerts) {
            if (a.getStationId() != null) {
                stationIds.add(a.getStationId());
            }
            if (a.getHandlerId() != null) {
                handlerIds.add(a.getHandlerId());
            }
        }

        Map<Long, RoadStation> stMap = new HashMap<>();
        if (!stationIds.isEmpty()) {
            List<RoadStation> stations = stationMapper.selectByIds(stationIds);
            if (stations != null) {
                for (RoadStation s : stations) {
                    stMap.put(s.getId(), s);
                }
            }
        }

        Map<Long, SysUser> userMap = new HashMap<>();
        if (!handlerIds.isEmpty()) {
            List<SysUser> users = userMapper.selectByIds(handlerIds);
            if (users != null) {
                for (SysUser u : users) {
                    userMap.put(u.getId(), u);
                }
            }
        }
        return new EnrichContext(stMap, userMap);
    }

    private AlertVO toAlertVO(CongestionAlert alert, EnrichContext ctx) {
        RoadStation st = ctx.stationMap().get(alert.getStationId());
        SysUser handler = alert.getHandlerId() != null ? ctx.userMap().get(alert.getHandlerId()) : null;
        return AlertVO.from(alert, st, handler);
    }

    private TrafficRecord findLatestRecord(Long stationId) {
        Page<TrafficRecord> latestPage = recordMapper.selectPage(
                Page.of(1, 1, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, stationId)
                        .orderByDesc(TrafficRecord::getRecordTime));
        return firstRecord(latestPage);
    }

    private String buildNearbySummary(RoadStation target) {
        if (target == null || target.getDistrict() == null || target.getDistrict().isBlank()) {
            return "";
        }
        Page<RoadStation> siblingPage = stationMapper.selectPage(
                Page.of(1, 6, false),
                new LambdaQueryWrapper<RoadStation>()
                        .eq(RoadStation::getStatus, 1)
                        .eq(RoadStation::getDistrict, target.getDistrict())
                        .ne(RoadStation::getId, target.getId())
                        .orderByAsc(RoadStation::getId));
        List<RoadStation> siblings = (siblingPage != null && siblingPage.getRecords() != null)
                ? siblingPage.getRecords()
                : Collections.emptyList();
        if (siblings.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (RoadStation sib : siblings) {
            TrafficRecord rec = findLatestRecord(sib.getId());
            if (rec == null) {
                continue;
            }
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

    private AtomicBoolean registerSseLifecycle(SseEmitter emitter) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> {
            cancelled.set(true);
            emitter.complete();
        });
        emitter.onError(ex -> cancelled.set(true));
        return cancelled;
    }

    private void sendEvent(SseEmitter emitter, AtomicBoolean cancelled, String name, Object payload, Long alertId) {
        if (cancelled.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(name).data(payload));
        } catch (IOException | IllegalStateException e) {
            cancelled.set(true);
            log.debug("SSE client disconnected during {} push for alert {}", name, alertId);
        }
    }

    private void executeSseTask(SseEmitter emitter, Long alertId, boolean isAdvice,
                                AtomicBoolean cancelled, Runnable task) {
        try {
            if (aiSseExecutor != null) {
                aiSseExecutor.execute(task);
            } else {
                CompletableFuture.runAsync(task);
            }
        } catch (RejectedExecutionException ex) {
            sendRejectedFallback(emitter, alertId, isAdvice, cancelled);
        }
    }

    private void sendRejectedFallback(SseEmitter emitter, Long alertId, boolean isAdvice, AtomicBoolean cancelled) {
        log.warn("aiSseExecutor 队列已满，触发 SSE 舱壁降级 (alertId={}, type={})",
                alertId, isAdvice ? "ai-advice" : "ai-chat");
        if (cancelled.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name("meta").data(AlertSseEventVO.Meta.from("fallback")));
            String fallbackText = isAdvice
                    ? "当前 AI 并发请求较多，已触发舱壁保护降级：建议优先人工核查路口实时饱和度，适当延长主拥堵方向绿灯配时 10~15 秒，并联动周边畅通路段实施远端诱导分流，待队列恢复后可点击“重新生成”获取完整 DeepSeek 预案。"
                    : "当前 AI 追问并发已达舱壁上限，已自动降级保护主链路，请稍后重试或参考已有疏导预案执行现场调度。";
            emitter.send(SseEmitter.event().name("chunk").data(AlertSseEventVO.Chunk.from(fallbackText)));
            AlertSseEventVO.Done donePayload = isAdvice
                    ? AlertSseEventVO.Done.adviceDegraded(alertId)
                    : AlertSseEventVO.Done.chatDegraded(alertId);
            emitter.send(SseEmitter.event().name("done").data(donePayload));
            emitter.complete();
        } catch (IOException | IllegalStateException ex) {
            cancelled.set(true);
            log.debug("SSE 舱壁降级事件推送时客户端已断开 (alertId={}): {}", alertId, ex.getMessage());
        }
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private <T> T firstRecord(Page<T> page) {
        if (page == null || page.getRecords() == null || page.getRecords().isEmpty()) {
            return null;
        }
        return page.getRecords().get(0);
    }

    private record EnrichContext(Map<Long, RoadStation> stationMap, Map<Long, SysUser> userMap) {}

    public record DispatchResult(int errorCode, String errorMessage, DispatchAlertVO payload) {
        public boolean isSuccess() {
            return payload != null;
        }

        public static DispatchResult ok(DispatchAlertVO payload) {
            return new DispatchResult(200, null, payload);
        }

        public static DispatchResult fail(int code, String message) {
            return new DispatchResult(code, message, null);
        }
    }
}
