# UTFP 城市交通流量监测与短时预测系统

[![CI](https://github.com/hahaha678/utfp-traffic-prediction/actions/workflows/ci.yml/badge.svg)](https://github.com/hahaha678/utfp-traffic-prediction/actions/workflows/ci.yml)
![version](https://img.shields.io/badge/version-2.0.0-blue)
![JDK](https://img.shields.io/badge/JDK-21%2B-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.5-6DB33F)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.0-6DB33F)
![Vue](https://img.shields.io/badge/Vue-3.5-42b883)
![Python](https://img.shields.io/badge/Python-3.10%2B-3776AB)
![Docker](https://img.shields.io/badge/Docker%20Compose-Ready-2496ED)

UTFP（Urban Traffic Flow Prediction）是一个基于 Web 的城市交通流量监测与短时预测平台。它采集路网卡口的流量、车速和占有率数据，在监控大屏和地图上实时展示路况；用神经网络和指数平滑模型预测未来 15 分钟到 6 小时的车流，并自动生成拥堵预警。调度员可以向 DeepSeek AI 调度助手追问疏导方案，派单后由系统记录处置过程，形成闭环。

<!-- TODO: 在 docs/images/ 下补充 2~3 张截图（监控大屏 / 预测对比 / AI 研判），并在此处引用 -->

---

## 目录

- [1. 功能特性](#1-功能特性)
- [2. 系统架构](#2-系统架构)
- [3. 环境要求](#3-环境要求)
- [4. 快速开始](#4-快速开始)
- [5. 目录结构](#5-目录结构)
- [6. 接口文档](#6-接口文档)
- [7. 核心模块说明](#7-核心模块说明)
- [8. 数据导入与 PeMS 数据集转换](#8-数据导入与-pems-数据集转换)
- [9. 运行测试](#9-运行测试)
- [10. 常见问题](#10-常见问题)
- [11. 生产部署注意事项](#11-生产部署注意事项)
- [12. 相关文档与致谢](#12-相关文档与致谢)

---

## 1. 功能特性

| 模块 | 功能 | 角色 |
|------|------|------|
| 交通态势大屏 | 近 24 小时 KPI 汇总（`O(1)` 索引聚合）、济南主城区离线地图卡口态势、各区拥堵指数排名；支持 30 秒动态 TTL 缓存 + SingleFlight 防击穿，数据变化时通过 WebSocket 推送原地刷新 | 全部 |
| 短时流量预测 | 支持 MLP_NN / LSTM / EWMA 三种模型，预测 1~24 步（每步 15 分钟），可同时运行两个模型对比，输出 MAE / RMSE / MAPE，可融合相邻卡口数据（含 `@RateLimit` 防护） | 全部 |
| 拥堵预警与 AI 调度 | 预警工单查询、派单（`@Idempotent` 防重）、乐观锁 CAS 处置防并发覆盖（冲突返 `409`）；DeepSeek 通过独立线程池 `aiSseExecutor` 以 SSE 流式输出疏导方案，支持多轮追问与 `@Tool` 实时查库 | 全部 |
| 卡口与数据管理 | 卡口增删改查、24 小时历史流量曲线、CSV 模板下载与 `INSERT IGNORE` 批量导入 | 查询：全部；编辑：ADMIN |
| 高并发流量上报网关 | 面向卡口/网关的批量上报接口（`POST /api/v1/ingest/traffic`，HTTP 202），`Semaphore(5000)` 整批原子背压 + 单写者 500ms/200 条去重排序批量 Upsert 削峰 | 上报：ADMIN；观测：全部 |
| 统计报表 | 导出历史流量、预警工单的 CSV 报表（含防公式注入与 `@RateLimit` 限流） | 全部 |
| 模拟实时采集 | 一键启停 / 单步推进的路况仿真，可只清理模拟产生的数据，用于演示完整链路 | 全部 |
| 用户与权限 | JWT 登录（IP 限流防爆破）、退出黑名单、5 分钟用户状态缓存 + 变更秒级驱逐；账号增删改、启停、重置密码 | ADMIN |
| 审计与运维 | 全链路 `TraceId`（跨前端 / 线程池 / Python 透传）、声明式 `@AuditLog` 异步审计、Micrometer/Prometheus 指标与大屏「📊 运行监控」抽屉（JVM / 缓存命中率 / 4 组线程池 / 削峰队列 / 慢请求追踪） | 审计日志：ADMIN；监控抽屉：全部已登录用户 |

## 2. 系统架构

```mermaid
flowchart LR
    U["浏览器 Vue 3 前端 :5173"]
    B["Spring Boot 业务后端 :8080"]
    P["FastAPI 预测微服务 :8001"]
    D["DeepSeek API（可选）"]
    M[("MySQL 8")]
    R[("Redis（可选）")]

    U -->|"REST /api"| B
    U <-->|"WebSocket STOMP /ws"| B
    U -->|"SSE AI 流式研判"| B
    B -->|"HTTP + Resilience4j 熔断"| P
    B -->|"Spring AI 熔断 + 限流"| D
    B --> M
    B -.->|"缓存 / 锁 / Stream，不可用时降级 Caffeine"| R
```

| 层 | 技术栈 |
|----|--------|
| 前端 | Vue 3.5、Vite 6、Element Plus、ECharts 5、Pinia、Vue Router、原生 WebSocket STOMP 客户端 |
| 后端 | Spring Boot 3.4.5、Spring Security + JJWT、MyBatis-Plus、Spring AI 1.0（OpenAI 兼容协议接入 DeepSeek）、Resilience4j、Redis + Caffeine、WebSocket (STOMP)、springdoc-openapi |
| 预测服务 | Python FastAPI、NumPy、scikit-learn |
| 存储 | MySQL 8.0（6 张核心表）、Redis（可选） |

## 3. 环境要求

| 组件 | 版本 | 是否必需 | 说明 |
|------|------|----------|------|
| JDK | 21+ | ✅ | `pom.xml` 目标版本为 21，已在 JDK 25 上验证 |
| Maven | 3.8+ | ✅ | |
| Node.js | 18+ | ✅ | Vite 6 要求 Node 18 及以上 |
| Python | 3.10+ | ✅ | 已在 3.12 上验证 |
| MySQL | 8.0+ | ✅ | |
| Redis | 6+ | ⭕ 可选 | 未启动时自动降级为 Caffeine 内存模式，功能不受影响 |
| DeepSeek API Key | — | ⭕ 可选 | 不配置时 AI 研判自动改用本地规则引擎 |

## 4. 快速开始

### 4.1 初始化数据库

在 MySQL 8.0 中依次执行以下两个脚本（Navicat / Workbench 或命令行均可）：

```powershell
# PowerShell 不支持 "<" 重定向，需借助 cmd
cmd /c "mysql -u root -p < sql\init_schema.sql"
cmd /c "mysql -u root -p < sql\seed_data.sql"
```

- `init_schema.sql`：创建 `utfp_traffic` 库及 6 张表
- `seed_data.sql`：写入 2 个演示账号、8 个济南卡口、768 条 15 分钟粒度的 24 小时流量记录、6 条预测对比记录、7 条预警工单和 10 条审计日志

### 4.2 配置环境变量

```powershell
Copy-Item .env.example .env
```

编辑 `.env`，**至少填写 `MYSQL_PASSWORD`**。全部变量如下：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DB` / `MYSQL_USER` | `127.0.0.1` / `3306` / `utfp_traffic` / `root` | 数据库连接 |
| `MYSQL_PASSWORD` | `123456` | **必填**，数据库密码 |
| `JWT_SECRET` | 内置演示密钥 | JWT 签名密钥，至少 32 字节；**不要写成空值**，否则后端启动失败 |
| `REDIS_ENABLED` / `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | `true` / `127.0.0.1` / `6379` / 空 | Redis 连接，不可用时自动降级 |
| `PREDICT_SERVICE_URL` | `http://127.0.0.1:8001` | 预测微服务地址 |
| `DEEPSEEK_API_KEY` | 空 | 留空则使用本地规则引擎 |
| `DEEPSEEK_BASE_URL` / `DEEPSEEK_MODEL` | `https://api.deepseek.com` / `deepseek-chat` | DeepSeek 接入参数 |

> [!NOTE]
> 后端通过 `spring.config.import: optional:file:../.env` 直接读取根目录的 `.env`，因此无论用一键脚本还是手动 `mvn spring-boot:run`，配置都会生效，无需再手动设置 `$env:XXX`。

### 4.3 安装依赖（首次）

```powershell
# Python 预测服务
cd predict-service
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt
cd ..

# 前端
cd frontend
npm install
cd ..
```

后端依赖由 Maven 在首次启动时自动下载。

### 4.4 启动服务

**方式 A：Windows 一键启动（推荐）**

```powershell
.\start_dev.ps1
```

脚本依次执行：加载 `.env` → 检查 Python 虚拟环境、JDK、Maven、Node、`node_modules` 和端口占用 → 分别打开 3 个终端窗口启动三个服务。可用参数：

| 参数 | 作用 |
|------|------|
| `-DryRun` | 只做环境检查并打印启动命令，不实际启动 |
| `-SkipPortCheck` | 跳过端口占用检查 |
| `-SkipEnv` | 不加载 `.env`，只使用系统环境变量 |

**方式 B：手动分别启动**（打开 3 个终端，均从项目根目录开始）

```powershell
# 终端 1：预测微服务 :8001
cd predict-service; .\.venv\Scripts\python.exe main.py

# 终端 2：业务后端 :8080
cd backend; mvn spring-boot:run

# 终端 3：前端 :5173
cd frontend; npm run dev
```

**方式 C：Docker Compose 一键全栈部署（推荐用于演示与交付）**

无需本机预先安装 MySQL、Redis、JDK、Python 或 Node.js，直接编排启动 `mysql:8.0`、`redis:7-alpine`、`predict-service`、`backend`、`frontend`（Nginx 网关）共 5 个容器：

```powershell
# 1. 一键构建并后台启动（无需 .env 文件，全部变量均提供安全默认值；如需自定义密码或 DeepSeek Key，可在 .env 中覆盖）
docker compose up -d --build

# 2. 查看 5 个服务的健康检查状态（等待全部 healthy）
docker compose ps

# 3. 实时查看后端日志（自动携带 [trace=...] 链路标识）
docker compose logs -f backend

# 4. 停止并移除容器（保留数据库与 Redis 持久化卷；如需连同数据卷一起清空可追加 -v）
docker compose down
```

- **默认入口**：浏览器访问 http://localhost（可通过环境变量 `FRONTEND_PORT` 覆盖，默认 `80`）；后端直连端口默认 `8080`（`BACKEND_PORT`）。
- **网关路由特性**（`frontend/nginx.conf`）：
  - SPA History 回退（`try_files $uri $uri/ /index.html`）；
  - `/api/v1/alerts/` 开启 SSE 无缓冲流式转发（`proxy_buffering off`、`proxy_read_timeout 3600s`），保障 DeepSeek 流式预案与追问逐字输出；
  - `/ws` 开启 WebSocket Upgrade，支持 STOMP 实时拥堵预警广播；
  - `/api/` 透传 `X-Trace-Id` 与真实客户端 IP（`X-Real-IP` / `X-Forwarded-For`）；
  - 显式拦截外网 `/actuator/` 并返回 `403`，避免向公网暴露内部监控端点。
- **数据库自动初始化**：首次启动时 `mysql` 容器强制以 `utf8mb4` 字符集按顺序执行 `01-init_schema.sql` 与 `02-seed_data.sql`，随后后端通过 Flyway 自动完成基线与增量迁移。

### 4.5 访问系统

| 入口 | 地址 |
|------|------|
| 前端界面 | http://localhost:5173 |
| 后端 Swagger 文档 | http://127.0.0.1:8080/swagger-ui/index.html |
| 后端健康检查 | http://127.0.0.1:8080/api/v1/health |
| 预测服务文档 | http://127.0.0.1:8001/docs |
| 预测服务健康检查 | http://127.0.0.1:8001/health（返回 `{"status":"UP"}`） |

默认演示账号：

| 角色 | 用户名 | 密码 |
|------|--------|------|
| 系统管理员 (ADMIN) | `admin` | `admin123` |
| 交通调度员 (DISPATCHER) | `dispatcher` | `123456` |

> [!WARNING]
> 默认账号、内置 JWT 密钥和数据库兜底密码 `123456` **仅供本地演示**。部署到任何共享环境前，必须在 `.env` 中设置随机生成的强 `JWT_SECRET`，并修改默认账号密码。

## 5. 目录结构

```text
utfp-project/
├── docker-compose.yml     # 5 服务生产编排（MySQL / Redis / Predict / Backend / Nginx Frontend）
├── .dockerignore          # Docker 构建上下文排除清单
├── .github/workflows/     # GitHub Actions 4-Job 并行 CI（backend / predict / frontend / docker）
├── start_dev.ps1          # Windows 一键启动脚本（自动加载 .env）
├── .env.example           # 环境变量模板
├── sql/                   # 建表脚本、增量迁移脚本（migrations/）、种子数据、CSV 导入样例
├── scripts/               # PeMS08 转换脚本（convert_pems.py）、高并发压测脚本（benchmark_concurrency.py）
├── docs/                  # 补充文档（模拟引擎、压测对比报告 benchmark_v1.6_report.md、需求与设计说明书）
├── predict-service/       # Python FastAPI 预测微服务（含 Dockerfile）
│   ├── main.py            #   入口：/health、/predict/short-term、/predict/compare（含 X-Trace-Id 中间件）
│   ├── models/            #   MLP 残差时序神经网络、EWMA 双指数平滑
│   ├── utils/             #   MAE / RMSE / MAPE 指标
│   └── tests/             #   单元测试
├── backend/               # Spring Boot 业务后端（含多阶段 Dockerfile）
│   └── src/main/java/com/utfp/traffic/
│       ├── controller/    #   11 个 REST 控制器（含高并发流量上报网关、可观测性聚合接口）
│       ├── service/       #   异步批量上报削峰、模拟实时采集引擎、异步审计日志服务
│       ├── ai/            #   Spring AI @Tool 业务查询工具
│       ├── client/        #   预测服务 / DeepSeek 客户端（熔断、限流、降级、X-Trace-Id 透传）
│       ├── infra/         #   TraceIdFilter、慢请求采样、两级缓存/SingleFlight/原子锁、@RateLimit/@Idempotent/@AuditLog AOP、Prometheus 指标绑定
│       ├── security/      #   JWT 生成、校验与过滤器
│       ├── config/        #   安全、4 组受管线程池 + MdcTaskDecorator、WebSocket、Spring AI、OpenAPI 配置
│       ├── entity/ mapper/#   MyBatis-Plus 实体与 O(1) 聚合/批量/乐观锁 Mapper
│       └── common/        #   统一响应（含 traceId）、409/429 业务异常与全局异常处理
└── frontend/              # Vue 3 前端（含多阶段 Dockerfile 与 nginx.conf）
    └── src/
        ├── views/         #   登录 / 大屏 / 预测 / 预警 / 卡口 / 用户 / 审计
        ├── components/    #   SystemMonitorDrawer（运行态监控抽屉）等公共组件
        ├── utils/wsClient.js  # STOMP 实时推送客户端
        └── assets/geo/    #   济南主城区离线 GeoJSON
```

## 6. 接口文档

完整的接口说明、参数和在线调试见 **Swagger UI**（http://127.0.0.1:8080/swagger-ui/index.html）。除登录和健康检查外，所有 `/api/v1/**` 接口都要在请求头中携带 `Authorization: Bearer <token>`。

| Swagger 分组 | 路径前缀 | 说明 |
|-------------|----------|------|
| 1. 认证授权与健康检查 | `/api/v1/auth`、`/api/v1/health` | 登录、退出（令牌加入黑名单）、获取当前用户 |
| 2. 交通态势监控大屏 | `/api/v1/dashboard` | KPI 汇总、地图卡口、各区排名 |
| 3. 监测卡口与 CSV 数据管理 | `/api/v1/stations`、`/api/v1/records` | 卡口增删改查、历史曲线、CSV 导入 |
| 4. 短时交通流量预测与评估 | `/api/v1/predictions` | 单模型预测、双模型对比、历史记录 |
| 5. 拥堵预警与 AI 调度助手 | `/api/v1/alerts` | 工单、派单、处置；`ai-advice` / `ai-chat` 以 SSE 流式返回 |
| 6. 安全审计日志 | `/api/v1/audit-logs` | 仅 ADMIN |
| 7. 系统中间件与可观测性监控 | `/api/v1/system` | 中间件运行状态、JVM/HTTP/缓存/线程池/慢接口全景监控 |
| 8. 统计报表导出 | `/api/v1/reports` | CSV 导出 |
| 9. 用户与角色管理 | `/api/v1/users` | 仅 ADMIN |
| 10. 模拟实时采集引擎 | `/api/v1/simulator` | 详见 [docs/simulator.md](docs/simulator.md) |
| 11. 高并发流量上报网关 | `/api/v1/ingest` | 批量异步削峰上报（HTTP 202）与队列指标观测 |

实时推送：WebSocket 端点 `/ws`（STOMP 协议，CONNECT 帧需携带 JWT），订阅主题 `/topic/alerts`。

## 7. 核心模块说明

- **短时预测**：后端调用 FastAPI 预测服务。`MLP_NN` 是轻量一阶残差时序神经网络，可融合相邻卡口的流量；`EWMA` 是双指数平滑基线模型。`/predict/compare` 用同一组数据同时运行两个模型并比较误差指标。
- **AI 调度助手**：基于 Spring AI 1.0 `ChatClient`。模型通过 `TrafficAiTools`（`@Tool`）实时查询卡口、流量和预警数据，并保存多轮对话上下文；Resilience4j 负责熔断（`deepseekAi`）和限流（每分钟 12 次），失败时自动改用本地专家规则引擎。
- **高并发读写治理与压测验证**：
  - **读链路**：大屏采用 `uk_station_time` 索引 `O(1)` 聚合 SQL 消除 N+1；`CacheAndLockService` 提供按条动态 TTL、`inFlight` SingleFlight 防击穿、`evictEpoch` 防脏回写、±20% TTL 抖动防雪崩、CAS 单线程探活与 Redis Lua 原子解锁/`SCAN` 前缀清理；`UserAuthCacheService` 实现 99%+ JWT 鉴权零查库且变更秒级驱逐。实测 100 并发冷读大屏 QPS 从 `413.76` 提升至 `2033.02`（**4.91x**），P95 延迟降低 **81.2%**，数据库回源 100→1。
  - **写链路与并发安全**：4 组有界线程池（`aiSseExecutor`、`ingestConsumerExecutor`、`asyncAuditExecutor`、`alertEventExecutor`）舱壁隔离；`TrafficIngestService` 以 `Semaphore(5000)` 整批原子背压 + 单写者去重排序攒批 `upsertBatch` 实现 `46,963 条/s` 异步受理与 `3,243 条/s` 端到端落库；预警工单通过 `version` 乐观锁 CAS（20 并发严格 1×200 + 19×409）、`@Idempotent` 幂等防重与 `@RateLimit`（Redis Lua / Caffeine 多窗口，429 + `Retry-After`）保障强一致与防刷。详见 [docs/benchmark_v1.6_report.md](docs/benchmark_v1.6_report.md)。
- **实时推送**：`AlertEventBus` 通过 `alertEventExecutor`、Redis Stream 和 WebSocket 广播预警与 `TRAFFIC_UPDATED` 事件，前端收到后防抖刷新。
- **模拟实时采集**：用于演示的路况仿真引擎，详见 [docs/simulator.md](docs/simulator.md)。
- **全链路追踪 `TraceId` 与日志归档**：入口过滤器 `TraceIdFilter`（最高优先级）在 `chain.doFilter` 之前校验/生成防 CRLF 注入的 16 位 `X-Trace-Id` 并回写响应头（确保 SSE 与 CSV 流式下载不丢失），同时注入 SLF4J MDC；经由 `MdcTaskDecorator` 透传至全部 4 组受管线程池，经由 `PythonPredictClient` 透传至 FastAPI 预测微服务。所有统一响应及 401/403/409/429/500 异常 JSON 均自动附带 `traceId`，前端发生 5xx 或网络异常时会在错误提示中展示 `TraceId` 便于快速排障；日志支持按天/20MB 滚动压缩归档至 `${LOG_PATH:-logs}`。
- **Prometheus 指标与大屏「运行态监控抽屉」**：通过 `UtfpMetricsBinder` 暴露 `utfp_cache_*`、`utfp_ingest_*`、`utfp_threadpool_*`、`utfp_slow_requests_total` 等标准化 Micrometer/Prometheus 指标（`/actuator/prometheus` 与 `/actuator/metrics/**` 要求 `ADMIN` 权限，且 Nginx 网关默认对公网返回 `403`）。在大屏顶部点击「📊 运行监控」按钮（或中间件状态徽章）即可打开运行态监控抽屉（聚合接口 `GET /api/v1/system/observability`），实时查看 JVM 堆内存/CPU、缓存命中率与 SingleFlight 合并数、4 组线程池活跃与队列水位、异步削峰管道、熔断器状态以及最近慢接口 `TraceId`（支持一键复制、5 秒自动轮询开关与深浅主题自适应）。
- **声明式 `@AuditLog` 与安全**：JWT 无状态认证 + 账号状态缓存秒级吊销；关键写操作通过声明式 `@AuditLog` AOP 与 `AsyncAuditLogService` 异步落库 `sys_audit_log`（异常、失败及重复检测分支不误记）。
- **Flyway 数据库演进与 CI/CD**：后端集成 Flyway（`baseline-on-migrate: true`），无缝兼容本地已有库与容器新库；GitHub Actions（`.github/workflows/ci.yml`）并行运行后端单测、预测服务单测、前端生产构建与 Docker 多阶段镜像构建校验。

## 8. 数据导入与 PeMS 数据集转换

**CSV 导入格式**（参考样例 [sql/sample_import.csv](sql/sample_import.csv)，也可以在"卡口管理"页面下载模板）：

```csv
station_code,record_time,flow_count,avg_speed,occupancy
JN-001,2026-12-20 08:15:00,1510,16.8,74.2
```

| 字段 | 说明 |
|------|------|
| `station_code` | 卡口编码，必须已在系统中存在 |
| `record_time` | `YYYY-MM-DD HH:MM:SS` |
| `flow_count` | 车流量（辆/小时） |
| `avg_speed` | 平均车速（km/h） |
| `occupancy` | 占有率（%），可省略 |

导入时遇到列数不足、卡口编码不存在等问题的行会被跳过，并在导入结果中逐行列出原因。

**PeMS08 公开数据集转换**：

```powershell
# 自测模式：自动生成样例数据，转换并校验
python scripts/convert_pems.py --demo

# 用内联映射把 PeMS 传感器编号转换为系统卡口编码
python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv --station-map "0=JN-001,1=JN-002,2=JN-003"

# 使用 JSON 映射文件，同时把 mph 换算为 km/h、把 5 分钟流量换算为小时流量
python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv --station-map station_map.json --speed-unit mph --flow-multiplier 12
```

## 9. 运行测试

```powershell
# 后端单元测试（96 项：TraceId/MDC/AOP审计/Prometheus指标/SingleFlight/乐观锁/限流/幂等/异步削峰/模拟引擎/报表转义等）
cd backend; mvn test

# 预测服务单元测试（11 项：含 X-Trace-Id 透传与 CRLF 清洗校验）
cd predict-service; .\.venv\Scripts\python.exe -m unittest discover -s tests -v

# 前端生产构建检查
cd frontend; npm run build

# 高并发压测验证（需后端已运行于 127.0.0.1:8080，压测后自动清理临时卡口 BENCH-TMP）
python scripts/benchmark_concurrency.py --mode full
```

## 10. 常见问题

<details>
<summary><b>运行 start_dev.ps1 提示"禁止运行脚本"</b></summary>

PowerShell 执行策略限制。可以临时绕过：

```powershell
powershell -ExecutionPolicy Bypass -File .\start_dev.ps1
```
</details>

<details>
<summary><b>后端启动报 WeakKeyException</b></summary>

`.env` 中写了 `JWT_SECRET=`（空值），或者密钥长度不足 32 字节。请删除该行或填写足够长的随机字符串。
</details>

<details>
<summary><b>端口 8001 / 8080 / 5173 被占用</b></summary>

```powershell
Get-NetTCPConnection -LocalPort 8080 -State Listen | Select-Object OwningProcess
Stop-Process -Id <PID>
```
</details>

<details>
<summary><b>没有安装 Redis，会影响使用吗？</b></summary>

不会。后端检测到 Redis 不可用时会自动降级为 Caffeine 内存模式，当前模式可以在系统监控面板或 `/api/v1/system/middleware-status` 中查看。单机演示不需要 Redis。
</details>

<details>
<summary><b>AI 研判返回的是"本地规则引擎"内容，而不是 DeepSeek 的回答</b></summary>

可能的原因：① 没有配置 `DEEPSEEK_API_KEY`；② 连续调用失败触发熔断（30 秒后自动半开重试）；③ 超过每分钟 12 次的限流。可以通过 http://127.0.0.1:8080/actuator/circuitbreakers 查看熔断状态。
</details>

<details>
<summary><b>预测请求失败或很慢</b></summary>

确认预测服务已启动（访问 http://127.0.0.1:8001/health）。连续失败会触发 `pythonPredict` 熔断，20 秒后自动半开重试。
</details>

<details>
<summary><b>终端输出中文乱码</b></summary>

先执行 `chcp 65001` 切换到 UTF-8 代码页；一键启动脚本已经自动设置了输出编码。
</details>

## 11. 生产部署注意事项

项目已提供完整的 Docker Compose 五服务生产编排（含 Nginx 反向代理、SSE 无缓冲与 WebSocket Upgrade 配置，见 [4.4 方式 C](#44-启动服务)）。若需部署到云主机或自定义运维环境，请注意：

1. **Docker Compose 部署**：使用 `docker compose up -d --build` 一键拉起全栈；生产环境务必通过宿主机 `.env` 或编排平台注入强随机 `JWT_SECRET` 与非默认 `MYSQL_PASSWORD`，并按需设置 `REDIS_PASSWORD`、`FRONTEND_PORT`。
2. **手动分离部署**：前端执行 `npm run build` 后将 `frontend/dist/` 托管至 Nginx，可参考 [frontend/nginx.conf](frontend/nginx.conf) 配置 `/api/`、SSE `/api/v1/alerts/`、WebSocket `/ws` 及屏蔽 `/actuator/`；后端执行 `mvn -DskipTests package` 打包并以系统环境变量注入配置运行；预测服务通过 `uvicorn main:app --host 0.0.0.0 --port 8001` 启动并由 `PREDICT_SERVICE_URL` 指向。
3. **安全加固**：设置至少 32 字节的强随机 `JWT_SECRET`，首次登录后立即修改 `admin` / `dispatcher` 默认密码，为 MySQL 创建最小权限专用账号，仅在内网或配合 `ADMIN` JWT 访问 `/actuator/prometheus`。

## 12. 相关文档与致谢

- [高并发压测量化对比报告 (v1.6)](docs/benchmark_v1.6_report.md)
- [模拟实时采集引擎说明](docs/simulator.md)
- [需求分析与系统设计说明书](docs/design/需求分析与系统设计说明书.md)
- [项目设计方案](docs/design/project_design_plan.md)

**数据集致谢**：PeMS08 数据来自美国加州交通局 Caltrans Performance Measurement System（PeMS，https://pems.dot.ca.gov/），整理后的基准版本由 Guo et al. 在 *Attention Based Spatial-Temporal Graph Convolutional Networks for Traffic Flow Forecasting*（AAAI 2019）中发布。系统内置的济南卡口种子数据为演示用的模拟数据。
