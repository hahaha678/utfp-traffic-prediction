# UTFP 核心工程架构与实现细节

本文档沉淀 UTFP（v2.1.0）后端分层架构、预测微服务、高并发读写治理、前端模块化实时链路与可观测性安全基线的关键实现机制，作为 [README.md](../README.md) 第 7 节「核心模块说明」的详细展开。

---

## 1. 短时交通流量预测与离线降级

- **在线模型与三模型全栈闭环（FastAPI `predict-service`）**：
  - `ST_GRU`（`predict-service/models/dl_gru_model.py`）：基于 ONNX Runtime 推理的轻量级时空残差 GRU（RevIN + 2 层 GRU + 线性残差跳连，支持可选 `speed` / `occupancy` / 邻站特征），历史不足 24 步或 ONNX 不可用时自动降级至 `EWMA` / `MLP_NN` 并如实上报 `model_used`。注：随仓库附带的默认权重 `models/artifacts/st_gru.onnx` 由离线脚本基于合成双峰仿真数据训练，`st_gru_meta.json` 中的 `val_metrics` 为合成验证集指标，不代表真实卡口精度；可通过 `training/train_st_gru.py --csv` 使用真实数据重新训练导出。
  - `MLP_NN`（`predict-service/models/mlp_nn_model.py`）：基于 `scikit-learn` 的 `MLPRegressor` 实现轻量一阶残差时序神经网络，结合滑动窗口差分、短期动量、可选周期时间编码与空间邻站融合（支持等长时序对齐与同区快照压力比两种模式），并通过留出回测输出 MAE / RMSE / MAPE。内置线程安全的有界 **TTL + LRU 预测结果缓存**（`_BoundedTTLLRUCache`，默认 `MLP_CACHE_MAXSIZE=256`、`MLP_CACHE_TTL_SEC=60.0`，按 `station_id`、序列长度、首尾时间戳、预测步长、窗口及 `blake2b` 内容摘要构建缓存键），避免短时间窗口内对相同输入重复拟合。
  - `EWMA`（`predict-service/models/ewma_model.py`）：双指数平滑基线模型。
  - `LSTM` 参数兼容：`/predict/short-term` 保留 `model_name="LSTM"` 作为历史接口别名，内部统一路由至 `MLP_NN` 执行并如实返回 `model_used="MLP_NN"`。
  - **三模型同屏对比全栈闭环**：前端 `PredictView.vue` 调用后端 `POST /api/v1/predictions/compare`，经 `PredictionService` 与 `PythonPredictClient.predictCompareModels()` 请求预测微服务 `POST /predict/compare-models`，使用对齐留出回测窗口（`_aligned_eval_steps`）执行 `ST_GRU` / `MLP_NN` / `EWMA` 三模型对比，如实返回 `st_gru_model_used` 与 `dl_model_ready`；`/predict/compare` 作为双模型（`MLP_NN` / `EWMA`）兼容端点保留，`/models/info` 暴露支持模型与元数据。
  - 辅助特征清洗：库表 `avg_speed` / `occupancy` 默认值 `0.00` 按"未采集"省略，占有率超过 100 时按 100 截断，避免脏数据误导模型或触发 422 校验失败。
- **`RestClient` 声明式熔断与本地降级（`PythonPredictClient` + `LocalFallbackPredictor`）**：
  - 后端将 HTTP 调用与本地降级解耦拆分：`PythonPredictClient` 基于 Spring Boot 3.4 `RestClient`（统一配置连接/读取超时与 `X-Trace-Id` MDC 透传拦截器）及 Resilience4j 声明式 `@CircuitBreaker(name = "pythonPredict")` 发起调用（连续失败触发熔断，20 秒后半开重试）。
  - 预测微服务离线、超时、返回非 200 / 空序列或熔断开启时，自动路由至 `LocalFallbackPredictor`：单模型接口降级为本地 Holt 阻尼趋势 EWMA（`EWMA_FALLBACK`）；三模型/双模型对比接口生成融合 Holt 趋势、短期动量、邻站均值与周期项的本地启发式曲线并与本地 EWMA 对比（三模型对比返回 `stGruModelUsed="MLP_NN_FALLBACK"`、`fallback=true`），两条曲线的 MAE / RMSE / MAPE 均通过历史序列真实滚动一步回测计算，前端同时显式标注降级状态。

---

## 2. AI 调度助手与前端 SSE 流式消费

- 基于 Spring AI 1.0 `ChatClient`（OpenAI 兼容协议接入 DeepSeek）。
- 通过 `TrafficAiTools`（`@Tool`）在推理过程中按需实时查库（卡口详情、近期流量、历史预警），支持多轮对话上下文追问。
- 流式输出运行在独立有界线程池 `aiSseExecutor` 上，避免长时间 SSE 阻塞 Tomcat 请求线程；Nginx 针对精确路径 `location = /api/v1/alerts` 单独代理（避免与下方 SSE 前缀冲突触发 301），针对 `/api/v1/alerts/` 关闭缓冲（`proxy_buffering off`、`proxy_read_timeout 3600s`）保障逐字输出。
- Resilience4j 负责 `deepseekAi` 熔断（30 秒后半开）与限流（每分钟 12 次）；未配置 Key、触发熔断或限流时，自动切换至本地专家规则引擎（`mode=local_fallback`）。
- **前端 SSE 客户端（`useAlertSse.js`）**：基于 `@microsoft/fetch-event-source` 封装通用 POST SSE Composable，解析 `meta` / `chunk` / `done` 事件；显式开启 `openWhenHidden: true` 避免切换标签页时断开并重发 POST 请求，在 `onerror` 完成状态清理后强制 `throw err` 阻断异常无限重试（防重复消耗 LLM Token），并在作用域销毁时通过 `AbortController` 自动中止流。

---

## 3. 后端分层架构、分页与 CSV 读写治理

- **Controller → Service → Mapper 清晰分层与强类型 DTO/VO**：
  - 11 个瘦控制器仅承担路由映射、权限注解、参数校验与响应封装；全部业务编排下沉至 11 个领域服务（`AuthService`、`DashboardService`、`StationService`、`PredictionService`、`AlertService`、`ReportService`、`UserService`、`ObservabilityService`、`TrafficIngestService`、`TrafficSimulatorService`、`AsyncAuditLogService`）。
  - 全面以强类型入参 DTO（`dto/{alert,prediction,station,user}`）与响应 VO（`vo/{alert,dashboard,ingest,prediction,report,station,system,user}`、`PageResult<T>`）替代弱类型 `Map`，保障接口契约清晰与编译期安全。
  - **事务边界收敛**：外部 Python/AI HTTP 调用、缓存驱逐与事件广播严格置于数据库事务之外；`PredictionService` / `AlertService` 使用 `TransactionTemplate` 精准包裹短事务，`StationService` 借助 `TransactionSynchronization.afterCommit` 保证事务提交后再驱逐缓存。
- **MyBatis-Plus 物理分页与 Apache Commons CSV**：
  - `MyBatisPlusConfig` 注册 `PaginationInnerInterceptor(DbType.MYSQL)`，卡口、预警、用户、审计列表统一返回标准 `PageResult<T>`；Top-N 查询统一使用 `Page.of(1, N, false)` 跳过冗余 `COUNT(*)`。
  - CSV 导入（`StationService`）：基于 Apache Commons CSV 解析 RFC 4180 CSV（自动剥离 UTF-8 BOM、逐行字段与范围校验、同文件去重），采用 200 条/批 `INSERT IGNORE` 幂等入库（批异常自动降级逐条容错），仅对真实新增的拥堵记录生成实时预警。
  - CSV 报表导出（`ReportService`）：采用 `StreamingResponseBody` + Apache Commons CSV `CSVPrinter` 实现 UTF-8 BOM 流式写出，并通过 `sanitizeCsvFormula` 对以 `= + - @ \t \r` 开头的单元格前置单引号防护表格公式注入。

---

## 4. 高并发读链路与缓存治理

- **消除 N+1 查询**：大屏汇总依托 `uk_station_time` 联合索引执行 `O(1)` 聚合 SQL，单次查询完成各卡口最新状态与汇总统计。
- **两级缓存与防击穿/雪崩/脏回写（`CacheAndLockService`）**：
  - **按条动态 TTL + ±20% TTL 抖动**：分散热点 key 过期时间，降低缓存雪崩风险。
  - **`inFlight` SingleFlight 防击穿**：同 key 并发未命中时合并为 1 次回源查库，其余请求等待并复用结果。
  - **`evictEpoch` 版本代数防脏回写**：写操作驱逐缓存时递增 `evictEpoch`，并发旧回源若发现版本过期则放弃回填，避免旧数据覆盖新写入。
  - **Redis 探活与降级**：采用 CAS 单线程探活避免故障风暴；Redis 不可用时秒级切换至本地 Caffeine 内存模式，分布式解锁采用 Redis Lua 脚本保证原子性，前缀清理使用 `SCAN` 替代阻塞式 `KEYS`。
- **鉴权缓存（`UserAuthCacheService`）**：将启用态与角色信息缓存 5 分钟，实现 99%+ JWT 鉴权请求零查库；管理员修改角色、禁用账号或重置密码时触发秒级精准驱逐。
- 实测效果：
  - **v2.1.0 Docker 真实 `REDIS` 模式实测**（基线 `dcc138c`）：100 并发冷读大屏 `852.38 QPS`（较基线 `413.76` 提升 2.06x），P95 延迟 `109.38 ms`（-52.5%），数据库回源由 100 次降至 1 次（`ΔdbLoads=1`、`Δcoalesced=15`、`Δhits=84`）；500 次热读 `1211.71 QPS`，缓存命中率 `97.11%`；
  - **本地单机 `CAFFEINE_FALLBACK` 无 Redis 基线**：100 并发冷读大屏 `2033.02 QPS`（4.91x），P95 延迟降低 81.2%，数据库回源 100→1。详见 [docs/test_plan.md](test_plan.md) 与 [docs/benchmark_v1.6_report.md](benchmark_v1.6_report.md)。

---

## 5. 高并发写链路与并发安全

- **四组有界线程池舱壁隔离**：
  - `aiSseExecutor`：AI SSE 流式研判专用；
  - `ingestConsumerExecutor`：高并发流量异步攒批单写者消费线程；
  - `asyncAuditExecutor`：声明式 `@AuditLog` 异步落库；
  - `alertEventExecutor`：实时预警与路况变更事件分发。
- **高并发流量上报削峰（`TrafficIngestService`）**：
  - 上报接口 `POST /api/v1/ingest/traffic` 采用 `Semaphore(5000)` 实施整批原子背压（配额不足直接拒绝而不部分入队），受理成功即返回 `HTTP 202`。
  - 后台单写者按 `500ms` 或 `200` 条窗口攒批，按 `(station_id, record_time)` 去重并排序后执行批量 `upsertBatch`，规避并发死锁并压缩数据库写放大。
  - 实测效果：v2.1.0 Docker 真实 `REDIS` 模式 50 并发 × 40 条突发受理吞吐 `35,063.3 条/s`（P95 `50.82 ms`），858.37 ms 队列排空，端到端落库吞吐 `2,184.81 条/s`（`persistedDelta=2000`）；本地单机 `CAFFEINE_FALLBACK` 基线受理吞吐 `46,963 条/s`、端到端落库 `3,243 条/s`。
- **并发一致性与防刷**：
  - 预警工单处置通过 `version` 字段实现乐观锁 CAS，并发写冲突返回 `409 Conflict`（20 并发严格 1×200 + 19×409）。
  - 派单等敏感写操作支持 `@Idempotent`（基于 `X-Idempotency-Key` 防重提交）。
  - 全局 `@RateLimit` 支持 Redis Lua 滑动/固定窗口与 Caffeine 本地多窗口降级，触发限流统一返回 `429` JSON 与 `Retry-After` 响应头。

---

## 6. 实时推送、模拟采集与前端模块化

- **事件总线与 Redis Stream 有界持久化（`AlertEventBus`）**：
  - 通过独立受管线程池 `alertEventExecutor` 隔离广播任务；Redis 在线时将预警事件写入 Redis Stream（`utfp:stream:alerts`）并按 `MAXLEN ~ 10000`（`CacheAndLockService.DEFAULT_STREAM_MAX_LEN`）执行近似裁剪，防止事件流长期运行导致内存无限增长；Redis 离线时自动降级为本地异步事件分发。
  - 通过 WebSocket STOMP（端点 `/ws`，订阅主题 `/topic/alerts`）向所有在线客户端实时广播新预警与 `TRAFFIC_UPDATED` 刷新事件。
- **双向心跳与 STOMP 客户端（`WebSocketConfig` + `wsClient.js`）**：
  - 后端 `WebSocketConfig` 为 SimpleBroker 配置专用 `wsHeartbeatTaskScheduler` 与 **10s 双向心跳**（`HEARTBEAT_INTERVAL_MS = 10_000L`），在 `StompJwtChannelInterceptor` 中拦截 `CONNECT` 帧校验 JWT、登出黑名单与账号状态，并复用 `utfp.cors.allowed-origins` 白名单控制握手来源。
  - 前端 `wsClient.js` 基于 `@stomp/stompjs` 实现双向 10s 心跳保活与指数退避重连（`2s → 30s` 上限），收到 `TRAFFIC_UPDATED` 后进行防抖聚合，原地刷新大屏指标与地图态势，无需整页重载。
- **前端工程模块化与按需打包**：
  - 通过 `utils/echarts.js` 基于 `echarts/core` 按需引入所需图表与组件，缩减打包体积；
  - 抽离 `useECharts`、`usePolling`、`useAlertSse` 三个 Composables 与 `components/{alerts,dashboard,monitor,predict,stations,users}/` 领域子组件，配套 Vitest + jsdom 单元测试与 ESLint 规范检查。
- 模拟实时采集引擎的设计与接口详见 [docs/simulator.md](simulator.md)。

---

## 7. 全链路追踪、可观测性与生产安全基线

- **全链路 `TraceId`**：
  - 最高优先级过滤器 `TraceIdFilter` 在 `chain.doFilter` 之前校验入参 `X-Trace-Id`（白名单正则清洗，防止 CRLF 日志注入），非法或缺失时生成 16 位十六进制 ID，立即写入响应头（确保 SSE 与 CSV 流式响应同样携带）并注入 SLF4J MDC；请求结束时以 DEBUG 级记录 `method/uri/status/elapsedMs`。
  - 通过 `MdcTaskDecorator` 自动透传至全部 4 组受管线程池，并通过 `PythonPredictClient` 的 `RestClient` 拦截器透传至 FastAPI 预测微服务（`main.py` 同样执行正则防 CRLF 清洗与日志打印）。
  - 所有统一响应体及 `401 / 403 / 404 / 405 / 406 / 409 / 429 / 500` 异常 JSON 均附带 `traceId`；`GlobalExceptionHandler` 对 500 内部异常统一返回脱敏提示并记录完整堆栈日志，前端在发生 5xx 或网络异常时展示 `TraceId` 便于快速排障。
  - 日志按天及 20MB 滚动压缩归档至 `${LOG_PATH:-logs}`。
- **Prometheus 指标与大屏运行监控抽屉**：
  - `UtfpMetricsBinder` 暴露 `utfp_cache_*`、`utfp_ingest_*`、`utfp_threadpool_*`、`utfp_slow_requests_total` 等标准化 Micrometer 指标。
  - 权限与暴露面分层控制：`/actuator/prometheus` 与 `/actuator/metrics/**` 要求 `ADMIN` 角色；`/actuator/health` 采用 `show-details: when-authorized`；Nginx 网关对公网 `/actuator*`、`/swagger-ui*`、`/v3/api-docs*` 统一返回 `403` 并下发安全响应头；Docker Compose 默认仅将后端端口绑定至 `127.0.0.1:8080`。
  - 大屏顶部「📊 运行监控」抽屉调用聚合接口 `GET /api/v1/system/observability`，实时展示 JVM 堆内存/CPU、缓存命中率与 SingleFlight 合并数、4 组线程池水位、异步削峰队列、熔断器状态及最近慢接口 `TraceId`（支持一键复制、5 秒自动轮询与深浅主题自适应）。
- **生产 `prod` Profile 安全基线与异步审计**：
  - 通过 `SPRING_PROFILES_ACTIVE=prod` 激活 `application-prod.yml`：① `ProdSecurityGuard` 强制校验 `JWT_SECRET`（拒绝空值、内置演示密钥与 `< 32` 字节弱密钥，不合法直接阻断启动），并对含 `*` 的 `CORS_ALLOWED_ORIGINS` 输出安全告警；② `SecurityConfig` 与 `WebSocketConfig` 同步读取受信任域名白名单并关闭公开 Swagger 放行（`utfp.docs.public-enabled=false`、`springdoc.*.enabled=false`）；③ `DataInitializer` 关闭默认弱口令账号初始化（`utfp.init.seed-default-users=false`）。
  - JWT 无状态认证 + 登出黑名单 + `UserAuthCacheService` 秒级吊销。
  - 关键写操作通过声明式 `@AuditLog` AOP 与 `AsyncAuditLogService` 异步写入 `sys_audit_log`，异常、业务失败及重复检测分支不误记。

---

## 8. 数据库演进与 CI/CD

- **Flyway 迁移**：后端集成 Flyway（`baseline-on-migrate: true`），同时兼容已有本地库与 Docker 容器首次初始化库。
- **GitHub Actions 4-Job 并行 CI**（`.github/workflows/ci.yml`）：并行校验后端单元测试（JDK 21）、预测服务单元测试（Python 3.12）、前端规范检查 + Vitest 单元测试 + 生产构建（Node 20：`npm run lint` / `npm run test` / `npm run build`）以及 `docker compose config` 与多阶段镜像构建。
