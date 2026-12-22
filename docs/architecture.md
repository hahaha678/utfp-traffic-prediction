# UTFP 核心工程架构与实现细节

本文档沉淀 UTFP 后端、预测微服务与可观测性链路的关键实现机制，作为 [README.md](../README.md) 第 7 节「核心模块说明」的详细展开。

---

## 1. 短时交通流量预测与离线降级

- **在线模型（FastAPI `predict-service`）**：
  - `ST_GRU`（`predict-service/models/dl_gru_model.py`）：基于 ONNX Runtime 推理的轻量级时空残差 GRU（RevIN + 2 层 GRU + 线性残差跳连，支持可选 `speed` / `occupancy` / 邻站特征），历史不足 24 步或 ONNX 不可用时自动降级至 `EWMA` / `MLP_NN` 并如实上报 `model_used`。注：随仓库附带的默认权重 `models/artifacts/st_gru.onnx` 由离线脚本基于合成双峰仿真数据训练，`st_gru_meta.json` 中的 `val_metrics` 为合成验证集指标，不代表真实卡口精度；可通过 `training/train_st_gru.py --csv` 使用真实数据重新训练导出。
  - `MLP_NN`（`predict-service/models/mlp_nn_model.py`）：基于 `scikit-learn` 的 `MLPRegressor` 实现轻量一阶残差时序神经网络，结合滑动窗口差分、短期动量、可选周期时间编码与空间邻站融合（支持等长时序对齐与同区快照压力比两种模式），并通过留出回测输出 MAE / RMSE / MAPE。
  - `EWMA`（`predict-service/models/ewma_model.py`）：双指数平滑基线模型。
  - `LSTM` 参数兼容：`/predict/short-term` 保留 `model_name="LSTM"` 作为历史接口别名，内部统一路由至 `MLP_NN` 执行并如实返回 `model_used="MLP_NN"`。
  - `/predict/compare` 使用对齐回测窗口执行 `MLP_NN` 与 `EWMA` 双模型对比（前端当前调用此接口）；新增 `/predict/compare-models` 支持三模型（`ST_GRU` / `MLP_NN` / `EWMA`）同窗口对比并返回 `st_gru_model_used`，`/models/info` 暴露支持模型与元数据。
  - 辅助特征清洗：库表 `avg_speed` / `occupancy` 默认值 `0.00` 按"未采集"省略，占有率超过 100 时按 100 截断，避免脏数据误导模型或触发 422 校验失败。
- **熔断与本地降级（`PythonPredictClient`）**：
  - 后端调用预测服务受 Resilience4j `pythonPredict` 熔断器保护（连续失败触发熔断，20 秒后半开重试）。
  - 预测微服务离线或超时时，自动降级至 Java 本地实现：单模型接口降级为本地 EWMA；双模型对比接口生成本地启发式曲线（融合 Holt 趋势、短期动量、邻站均值与周期项）并与本地 EWMA 对比，两条曲线的 MAE / RMSE / MAPE 均通过历史序列真实滚动一步回测计算，前端同时显式标注「离线降级（本地启发式曲线，非 MLP）」。

---

## 2. AI 调度助手与降级策略

- 基于 Spring AI 1.0 `ChatClient`（OpenAI 兼容协议接入 DeepSeek）。
- 通过 `TrafficAiTools`（`@Tool`）在推理过程中按需实时查库（卡口详情、近期流量、历史预警），支持多轮对话上下文追问。
- 流式输出运行在独立有界线程池 `aiSseExecutor` 上，避免长时间 SSE 阻塞 Tomcat 请求线程；Nginx 针对 `/api/v1/alerts/` 关闭缓冲（`proxy_buffering off`、`proxy_read_timeout 3600s`）保障逐字输出。
- Resilience4j 负责 `deepseekAi` 熔断（30 秒后半开）与限流（每分钟 12 次）；未配置 Key、触发熔断或限流时，自动切换至本地专家规则引擎。

---

## 3. 高并发读链路与缓存治理

- **消除 N+1 查询**：大屏汇总依托 `uk_station_time` 联合索引执行 `O(1)` 聚合 SQL，单次查询完成各卡口最新状态与汇总统计。
- **两级缓存与防击穿/雪崩/脏回写（`CacheAndLockService`）**：
  - **按条动态 TTL + ±20% TTL 抖动**：分散热点 key 过期时间，降低缓存雪崩风险。
  - **`inFlight` SingleFlight 防击穿**：同 key 并发未命中时合并为 1 次回源查库，其余请求等待并复用结果。
  - **`evictEpoch` 版本代数防脏回写**：写操作驱逐缓存时递增 `evictEpoch`，并发旧回源若发现版本过期则放弃回填，避免旧数据覆盖新写入。
  - **Redis 探活与降级**：采用 CAS 单线程探活避免故障风暴；Redis 不可用时秒级切换至本地 Caffeine 内存模式，分布式解锁采用 Redis Lua 脚本保证原子性，前缀清理使用 `SCAN` 替代阻塞式 `KEYS`。
- **鉴权缓存（`UserAuthCacheService`）**：将启用态与角色信息缓存 5 分钟，实现 99%+ JWT 鉴权请求零查库；管理员修改角色、禁用账号或重置密码时触发秒级精准驱逐。
- 实测效果（本地单机 `CAFFEINE_FALLBACK` 无 Redis 模式）：100 并发冷读大屏 QPS 从 `413.76` 提升至 `2033.02`（4.91x），P95 延迟降低 81.2%，数据库回源由 100 次降至 1 次。详见 [docs/benchmark_v1.6_report.md](benchmark_v1.6_report.md)。

---

## 4. 高并发写链路与并发安全

- **四组有界线程池舱壁隔离**：
  - `aiSseExecutor`：AI SSE 流式研判专用；
  - `ingestConsumerExecutor`：高并发流量异步攒批单写者消费线程；
  - `asyncAuditExecutor`：声明式 `@AuditLog` 异步落库；
  - `alertEventExecutor`：实时预警与路况变更事件分发。
- **高并发流量上报削峰（`TrafficIngestService`）**：
  - 上报接口 `POST /api/v1/ingest/traffic` 采用 `Semaphore(5000)` 实施整批原子背压（配额不足直接拒绝而不部分入队），受理成功即返回 `HTTP 202`。
  - 后台单写者按 `500ms` 或 `200` 条窗口攒批，按 `(station_id, record_time)` 去重并排序后执行批量 `upsertBatch`，规避并发死锁并压缩数据库写放大。
  - 实测效果（本地单机 `CAFFEINE_FALLBACK` 无 Redis 模式）：50 并发 × 40 条突发受理吞吐 `46,963 条/s`，端到端落库吞吐 `3,243 条/s`。
- **并发一致性与防刷**：
  - 预警工单处置通过 `version` 字段实现乐观锁 CAS，并发写冲突返回 `409 Conflict`（20 并发严格 1×200 + 19×409）。
  - 派单等敏感写操作支持 `@Idempotent`（基于 `X-Idempotency-Key` 防重提交）。
  - 全局 `@RateLimit` 支持 Redis Lua 滑动/固定窗口与 Caffeine 本地多窗口降级，触发限流统一返回 `429` JSON 与 `Retry-After` 响应头。

---

## 5. 实时推送与模拟采集

- `AlertEventBus` 通过 `alertEventExecutor`、Redis Stream（降级时走本地事件分发）和 WebSocket STOMP（端点 `/ws`，订阅 `/topic/alerts`）推送新预警与 `TRAFFIC_UPDATED` 事件。
- 前端收到 `TRAFFIC_UPDATED` 后进行防抖聚合，原地刷新大屏指标与地图态势，无需整页重载。
- 模拟实时采集引擎的设计与接口详见 [docs/simulator.md](simulator.md)。

---

## 6. 全链路追踪、可观测性与安全审计

- **全链路 `TraceId`**：
  - 最高优先级过滤器 `TraceIdFilter` 在 `chain.doFilter` 之前校验入参 `X-Trace-Id`（白名单正则清洗，防止 CRLF 日志注入），非法或缺失时生成 16 位十六进制 ID，立即写入响应头（确保 SSE 与 CSV 流式响应同样携带）并注入 SLF4J MDC。
  - 通过 `MdcTaskDecorator` 自动透传至全部 4 组受管线程池，并通过 `PythonPredictClient` 请求头透传至 FastAPI 预测微服务（`main.py` 同样执行正则防 CRLF 清洗与日志打印）。
  - 所有统一响应体及 `401 / 403 / 409 / 429 / 500` 异常 JSON 均附带 `traceId`；前端在发生 5xx 或网络异常时展示 `TraceId` 便于快速排障。
  - 日志按天及 20MB 滚动压缩归档至 `${LOG_PATH:-logs}`。
- **Prometheus 指标与大屏运行监控抽屉**：
  - `UtfpMetricsBinder` 暴露 `utfp_cache_*`、`utfp_ingest_*`、`utfp_threadpool_*`、`utfp_slow_requests_total` 等标准化 Micrometer 指标。
  - 权限与暴露面分层控制：`/actuator/prometheus` 与 `/actuator/metrics/**` 要求 `ADMIN` 角色；`/actuator/health` 采用 `show-details: when-authorized`；Nginx 网关对公网 `/actuator` 返回 `403`；Docker Compose 默认仅将后端端口绑定至 `127.0.0.1:8080`。
  - 大屏顶部「📊 运行监控」抽屉调用聚合接口 `GET /api/v1/system/observability`，实时展示 JVM 堆内存/CPU、缓存命中率与 SingleFlight 合并数、4 组线程池水位、异步削峰队列、熔断器状态及最近慢接口 `TraceId`（支持一键复制、5 秒自动轮询与深浅主题自适应）。
- **安全与异步审计**：
  - JWT 无状态认证 + 登出黑名单 + `UserAuthCacheService` 秒级吊销。
  - 关键写操作通过声明式 `@AuditLog` AOP 与 `AsyncAuditLogService` 异步写入 `sys_audit_log`，异常、业务失败及重复检测分支不误记。

---

## 7. 数据库演进与 CI/CD

- **Flyway 迁移**：后端集成 Flyway（`baseline-on-migrate: true`），同时兼容已有本地库与 Docker 容器首次初始化库。
- **GitHub Actions 4-Job 并行 CI**（`.github/workflows/ci.yml`）：并行校验后端单元测试、预测服务单元测试、前端生产构建以及 `docker compose config` 与多阶段镜像构建。
