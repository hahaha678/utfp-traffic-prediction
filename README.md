# UTFP 城市交通流量监测与短时预测系统

[![CI](https://github.com/hahaha678/utfp-traffic-prediction/actions/workflows/ci.yml/badge.svg)](https://github.com/hahaha678/utfp-traffic-prediction/actions/workflows/ci.yml)
![version](https://img.shields.io/badge/version-2.1.0-blue)
![JDK](https://img.shields.io/badge/JDK-21%2B-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.5-6DB33F)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.0-6DB33F)
![Vue](https://img.shields.io/badge/Vue-3.5-42b883)
![Python](https://img.shields.io/badge/Python-3.10%2B-3776AB)
![Docker](https://img.shields.io/badge/Docker%20Compose-Ready-2496ED)

UTFP（Urban Traffic Flow Prediction）是一个基于 Web 的城市交通流量监测与短时预测平台。它采集路网卡口的流量、车速和占有率数据，在监控大屏和地图上实时展示路况；用轻量神经网络和指数平滑模型预测未来 15 分钟到 6 小时的车流，并自动生成拥堵预警。调度员可以向 DeepSeek AI 调度助手追问疏导方案，派单后由系统记录处置过程，形成闭环。

---

## 目录

- [1. 功能特性](#1-功能特性)
- [2. 系统架构](#2-系统架构)
- [3. 环境要求](#3-环境要求)
- [4. 快速开始](#4-快速开始)
  - [4.1 获取代码](#41-获取代码)
  - [4.2 方式一：Docker Compose 一键全栈启动（推荐）](#42-方式一docker-compose-一键全栈启动推荐)
  - [4.3 方式二：本地源码启动（开发调试）](#43-方式二本地源码启动开发调试)
  - [4.4 访问系统与演示账号](#44-访问系统与演示账号)
- [5. 目录结构](#5-目录结构)
- [6. 接口文档](#6-接口文档)
- [7. 核心模块说明](#7-核心模块说明)
- [8. 数据导入与 PeMS 数据集转换](#8-数据导入与-pems-数据集转换)
- [9. 运行测试](#9-运行测试)
- [10. 常见问题](#10-常见问题)
- [11. 生产部署注意事项](#11-生产部署注意事项)
- [12. 相关文档与声明](#12-相关文档与声明)

---

## 1. 功能特性

| 模块 | 业务功能 | 适用角色 |
|------|----------|----------|
| 交通态势大屏 | 近 24 小时 KPI 汇总、济南主城区离线地图卡口态势、各区拥堵指数排名；路况变化时实时推送原地刷新 | 全部 |
| 短时流量预测 | 支持 `ST_GRU`（ONNX 轻量时空残差 GRU，默认权重基于合成双峰数据训练）、`MLP_NN` 与 `EWMA` 三种模型（单模型接口保留 `LSTM` 参数别名向后兼容，实际由 `MLP_NN` 执行），预测未来 1~24 步（每步 15 分钟），支持三模型（`ST_GRU` / `MLP_NN` / `EWMA`）同屏对比、MAE / RMSE / MAPE 误差评估及相邻卡口空间融合 | 全部 |
| 拥堵预警与 AI 调度 | 预警工单检索、派单、处置闭环与并发防覆盖；集成 DeepSeek AI 调度助手以流式输出疏导方案，支持多轮追问并实时查询卡口与预警数据 | 全部 |
| 卡口与数据管理 | 卡口增删改查、24 小时历史流量曲线、CSV 模板下载与批量导入（逐行校验与去重入库） | 查询：全部；编辑：ADMIN |
| 批量流量上报网关 | 面向卡口/采集网关的高并发异步批量流量上报接口（`POST /api/v1/ingest/traffic`）及队列状态观测 | 上报：ADMIN；观测：全部 |
| 统计报表 | 导出历史流量、预警工单的 CSV 报表（含防表格公式注入处理） | 全部 |
| 模拟实时采集 | 一键启停 / 单步推进的路况仿真，支持只清理模拟产生的数据，便于演示完整业务链路 | 全部 |
| 用户与权限 | JWT 登录与登出失效、账号增删改、启停与重置密码，支持管理员（ADMIN）与调度员（DISPATCHER）角色隔离 | ADMIN |
| 审计与运维监控 | 操作审计日志查询、全链路异常追踪与大屏「📊 运行监控」抽屉（查看服务状态、缓存、线程池、队列与慢接口） | 审计日志：ADMIN；监控抽屉：全部已登录用户 |

### 界面预览

> 以下为 Docker Compose 五容器全栈（真实 Redis 模式）实机运行截图，更多界面截图（浅色主题大屏 `dashboard-light.png`、运行监控抽屉 `system-monitor.png`、卡口分页与 CSV 管理 `stations-csv.png`）见 [docs/images/](docs/images/)。

**交通态势监控大屏（深色主题 · 济南离线地图 / 行政区拥堵排名 / STOMP 实时推送）**

![交通态势监控大屏](docs/images/dashboard-dark.png)

**短时交通流量预测（ST_GRU / MLP_NN / EWMA 三模型同屏对比与误差评估）**

![三模型短时交通流量预测](docs/images/predict-3models.png)

**拥堵预警中心与 DeepSeek AI 调度副驾驶（SSE 流式预案 + 多轮 `@Tool` 追问）**

![拥堵预警中心与AI调度副驾驶](docs/images/alerts-ai-sse.png)

## 2. 系统架构

```mermaid
flowchart LR
    U["浏览器 Vue 3 前端"]
    G["Nginx 网关 :80（Docker） / Vite 开发代理 :5173（本地）"]
    B["Spring Boot 业务后端 :8080"]
    P["FastAPI 预测微服务 :8001"]
    D["DeepSeek API（可选）"]
    M[("MySQL 8")]
    R[("Redis（可选）")]

    U -->|"HTTP / WS / SSE"| G
    G -->|"REST /api（拦截公网 /actuator）"| B
    G <-->|"WebSocket STOMP /ws"| B
    G -->|"SSE 无缓冲流式 /api/v1/alerts/"| B
    B -->|"HTTP + Resilience4j 熔断"| P
    B -->|"Spring AI 熔断 + 限流"| D
    B --> M
    B -.->|"缓存 / 锁 / Stream，不可用时降级 Caffeine"| R
```

| 层 | 技术栈 |
|----|--------|
| 前端与网关 | Vue 3.5、Vite 6、Element Plus、ECharts 5（`echarts/core` 按需引入）、Pinia、Vue Router、`@stomp/stompjs`（双向心跳）、`@microsoft/fetch-event-source`（POST SSE）、Nginx |
| 后端 | Spring Boot 3.4.5、Spring Security + JJWT、MyBatis-Plus、Flyway、Spring AI 1.0（OpenAI 兼容协议接入 DeepSeek）、Resilience4j、Redis + Caffeine、WebSocket (STOMP)、springdoc-openapi |
| 预测服务 | Python FastAPI、ONNX Runtime、NumPy、scikit-learn |
| 存储 | MySQL 8.0（6 张核心表）、Redis（可选） |

## 3. 环境要求

> [!TIP]
> **Docker Compose 一键部署模式**仅需安装 **Docker（含 Compose v2）**，无需本机预先安装 JDK、Maven、Node.js、Python、MySQL 或 Redis。

若需**本地源码开发调试**，环境要求如下：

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

### 4.1 获取代码

以下命令在 Linux / macOS（`bash` / `zsh`）与 Windows（PowerShell 5.1+）中均可直接执行：

```bash
git clone https://github.com/hahaha678/utfp-traffic-prediction.git
cd utfp-traffic-prediction
```

### 4.2 方式一：Docker Compose 一键全栈启动（推荐）

编排启动 `mysql:8.0`、`redis:7-alpine`、`predict-service`、`backend`、`frontend`（Nginx 网关）共 5 个容器。以下命令在 **bash / PowerShell 通用**：

```bash
# 1. 一键构建并后台启动（无需 .env 文件，全部变量均有默认值；如需自定义密码、端口或 DeepSeek Key，可复制 .env.example 为 .env 覆盖）
docker compose up -d --build

# 2. 查看 5 个服务的健康检查状态（等待全部 healthy）
docker compose ps

# 3. 实时查看后端日志（自动携带 [trace=...] 链路标识）
docker compose logs -f backend

# 4. 停止并移除容器（保留数据库与 Redis 持久化卷；如需清空数据卷追加 -v）
docker compose down
```

- **默认入口与端口安全**：
  - 前端 Nginx 默认监听 `http://localhost`（`80` 端口）。**Windows 环境下 `80` 端口常被 IIS 或系统服务占用**，可在 `.env` 中设置 `FRONTEND_PORT=8088` 后重启；
  - 后端宿主机端口默认仅绑定回环网卡 `127.0.0.1:8080`（可通过 `BACKEND_BIND` / `BACKEND_PORT` 配置），避免公网绕过 Nginx 直接访问 `/actuator/` 或 Swagger；
  - 预测微服务 `predict-service` 仅在 Docker 内网 `expose` `8001` 端口，不对宿主机暴露。
- **网关与自动初始化**：
  - [frontend/nginx.conf](frontend/nginx.conf) 内置 SPA History 回退、`location = /api/v1/alerts` 精确代理（规避尾斜杠 301）、`/api/v1/alerts/` SSE 无缓冲流式转发、`/ws` WebSocket Upgrade、`X-Trace-Id` 与客户端真实 IP 透传、基础安全响应头（`nosniff` / `SAMEORIGIN` / `Referrer-Policy`），以及拦截公网 `/actuator*`、`/swagger-ui*`、`/v3/api-docs*` 返回 `403`；
  - 首次启动时 `mysql` 容器按序执行 `init_schema.sql` 与 `seed_data.sql`（`utf8mb4`），随后后端由 Flyway 完成基线与增量迁移。

### 4.3 方式二：本地源码启动（开发调试）

<details>
<summary><b>展开查看本地源码启动步骤（支持 Linux / macOS 与 Windows）</b></summary>

#### 1. 初始化数据库

在 MySQL 8.0 中依次执行建表脚本与种子数据：

```bash
# Linux / macOS (bash)
mysql -u root -p < sql/init_schema.sql
mysql -u root -p < sql/seed_data.sql
```

```powershell
# Windows (PowerShell 不支持 "<" 重定向，需借助 cmd)
cmd /c "mysql -u root -p < sql\init_schema.sql"
cmd /c "mysql -u root -p < sql\seed_data.sql"
```

- `init_schema.sql`：创建 `utfp_traffic` 库及 6 张表；
- `seed_data.sql`：写入 2 个演示账号、8 个济南卡口、768 条 15 分钟粒度的 24 小时流量记录、6 条预测对比记录、7 条预警工单和 10 条审计日志。

#### 2. 配置环境变量

```bash
# Linux / macOS
cp .env.example .env
```

```powershell
# Windows PowerShell
Copy-Item .env.example .env
```

编辑 `.env`，**至少填写 `MYSQL_PASSWORD`**。主要变量如下：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DB` / `MYSQL_USER` | `127.0.0.1` / `3306` / `utfp_traffic` / `root` | 数据库连接 |
| `MYSQL_PASSWORD` | `123456` | **必填**，数据库密码 |
| `JWT_SECRET` | 内置演示密钥 | JWT 签名密钥，至少 32 字节；**不要写成空值**，否则后端启动失败（`prod` 模式下禁用默认密钥） |
| `SPRING_PROFILES_ACTIVE` | 空（默认开发/演示） | 设为 `prod` 时激活生产安全基线（强制强 `JWT_SECRET`、关闭默认弱口令初始化与公开 Swagger） |
| `CORS_ALLOWED_ORIGINS` | `*`（`prod` 下默认 `https://localhost`） | CORS 与 WebSocket STOMP 允许来源白名单（逗号分隔） |
| `REDIS_ENABLED` / `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | `true` / `127.0.0.1` / `6379` / 空 | Redis 连接，不可用时自动降级 |
| `PREDICT_SERVICE_URL` | `http://127.0.0.1:8001` | 预测微服务地址 |
| `DEEPSEEK_API_KEY` | 空 | 留空则使用本地规则引擎 |
| `DEEPSEEK_BASE_URL` / `DEEPSEEK_MODEL` | `https://api.deepseek.com` / `deepseek-chat` | DeepSeek 接入参数 |
| `FRONTEND_PORT` / `BACKEND_BIND` / `BACKEND_PORT` | `80` / `127.0.0.1` / `8080` | Docker Compose 可选端口与网卡绑定 |

> [!NOTE]
> 后端通过 `spring.config.import: optional:file:../.env[.properties]` 直接读取根目录的 `.env`，无论用一键脚本还是手动 `mvn spring-boot:run` 均自动生效。

#### 3. 安装依赖（首次）

```bash
# Linux / macOS
cd predict-service
python3 -m venv .venv
./.venv/bin/pip install -r requirements.txt
cd ../frontend
npm install
cd ..
```

```powershell
# Windows PowerShell
cd predict-service
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt
cd ..\frontend
npm install
cd ..
```

后端依赖由 Maven 在首次启动时自动下载。

#### 4. 启动服务

**Windows 一键启动**（自动加载 `.env`、检查环境与端口并分别拉起 3 个窗口；支持 `-DryRun` / `-SkipPortCheck` / `-SkipEnv`）：

```powershell
.\start_dev.ps1
```

**跨平台手动分别启动**（打开 3 个终端，均从项目根目录开始）：

```bash
# Linux / macOS
# 终端 1：预测微服务 :8001
cd predict-service && ./.venv/bin/python main.py
# 终端 2：业务后端 :8080
cd backend && mvn spring-boot:run
# 终端 3：前端 :5173
cd frontend && npm run dev
```

```powershell
# Windows PowerShell
# 终端 1：预测微服务 :8001
cd predict-service; .\.venv\Scripts\python.exe main.py
# 终端 2：业务后端 :8080
cd backend; mvn spring-boot:run
# 终端 3：前端 :5173
cd frontend; npm run dev
```

</details>

### 4.4 访问系统与演示账号

| 入口 | Docker Compose 模式 | 本地源码模式 | 说明 |
|------|---------------------|--------------|------|
| 前端界面 | http://localhost（若改端口则为 `http://localhost:<FRONTEND_PORT>`） | http://localhost:5173 | Web 主入口 |
| 后端 Swagger 文档 | http://127.0.0.1:8080/swagger-ui/index.html | http://127.0.0.1:8080/swagger-ui/index.html | Docker 模式默认仅绑定 `127.0.0.1` |
| 后端健康检查 | http://127.0.0.1:8080/api/v1/health | http://127.0.0.1:8080/api/v1/health | 返回服务健康状态 |
| 预测服务文档 | *仅容器内网可访问* | http://127.0.0.1:8001/docs | Docker 模式未向宿主机映射 `8001` |
| 预测服务健康检查 | *仅容器内网可访问* | http://127.0.0.1:8001/health | 返回 `{"status":"UP"}` |

默认演示账号：

| 角色 | 用户名 | 密码 |
|------|--------|------|
| 系统管理员 (ADMIN) | `admin` | `admin123` |
| 交通调度员 (DISPATCHER) | `dispatcher` | `123456` |

> [!WARNING]
> 默认账号、内置 JWT 密钥和数据库兜底密码 `123456` **仅供本地演示**。部署到任何共享环境前，必须在 `.env` 中设置随机生成的强 `JWT_SECRET`，并修改默认账号密码。

## 5. 目录结构

```text
utfp-traffic-prediction/
├── docker-compose.yml     # 5 服务编排（MySQL / Redis / Predict / Backend / Nginx Frontend）
├── .dockerignore          # Docker 构建上下文排除清单
├── .github/workflows/     # GitHub Actions 4-Job 并行 CI（backend / predict / frontend / docker）
├── start_dev.ps1          # Windows 一键启动脚本（自动加载 .env）
├── .env.example           # 环境变量模板
├── sql/                   # 建表脚本、增量迁移脚本（migrations/）、种子数据、CSV 导入样例
├── scripts/               # PeMS08 转换脚本（convert_pems.py）、高并发压测脚本（benchmark_concurrency.py）
├── docs/                  # 工程架构文档（architecture.md）、综合测试方案（test_plan.md）、压测报告、模拟引擎、实机截图（images/）与设计阶段文档
├── predict-service/       # Python FastAPI 预测微服务（含 Dockerfile）
│   ├── main.py            #   入口：/health、/models/info、/predict/short-term、/predict/compare、/predict/compare-models（含 X-Trace-Id 中间件）
│   ├── models/            #   ONNX 时空残差 GRU（dl_gru_model.py + artifacts/）、MLP 残差时序神经网络与 TTL/LRU 缓存（mlp_nn_model.py）、EWMA 双指数平滑（ewma_model.py）
│   ├── training/          #   ST_GRU 离线 PyTorch 训练与 ONNX 导出脚本（train_st_gru.py，不进入线上镜像）
│   ├── utils/             #   MAE / RMSE / MAPE 指标
│   └── tests/             #   单元测试
├── backend/               # Spring Boot 业务后端（含多阶段 Dockerfile）
│   └── src/main/java/com/utfp/traffic/
│       ├── controller/    #   11 个瘦 REST 控制器（仅负责路由、鉴权与参数校验，含高并发上报网关与可观测性接口）
│       ├── service/       #   11 个领域服务（Auth / Dashboard / Station / Prediction / Alert / Report / User / Observability / TrafficIngest / TrafficSimulator / AsyncAuditLog）
│       ├── dto/           #   按领域分包的强类型请求 DTO（alert / prediction / station / user）
│       ├── vo/            #   强类型响应 VO（alert / dashboard / ingest / prediction / report / station / system / user）与统一分页对象 PageResult
│       ├── ai/            #   Spring AI @Tool 业务查询工具（TrafficAiTools）
│       ├── client/        #   PythonPredictClient（RestClient + @CircuitBreaker）、LocalFallbackPredictor（本地回测降级）、DeepSeekClient
│       ├── infra/         #   TraceIdFilter、SlowRequestTracker、CacheAndLockService、AlertEventBus（Redis Stream MAXLEN）、UserAuthCacheService、@RateLimit/@Idempotent/@AuditLog AOP、UtfpMetricsBinder
│       ├── security/      #   JwtUtil 与 JwtAuthFilter
│       ├── config/        #   SecurityConfig、ProdSecurityGuard、DataInitializer、MyBatisPlusConfig、ThreadPoolConfig + MdcTaskDecorator、WebSocketConfig、SpringAiConfig、OpenApiConfig
│       ├── entity/ mapper/#   MyBatis-Plus 实体与 O(1) 聚合/批量/乐观锁 Mapper
│       └── common/        #   统一响应 ApiResponse（含 traceId）、409/429 业务异常与 GlobalExceptionHandler（404/405/406/500 脱敏）
└── frontend/              # Vue 3 前端（含多阶段 Dockerfile 与 nginx.conf）
    └── src/
        ├── views/         #   登录 / 大屏 / 预测 / 预警 / 卡口 / 用户 / 审计 / 布局
        ├── components/    #   SystemMonitorDrawer 与按领域拆分的子组件目录：alerts / dashboard / monitor / predict / stations / users（含 __tests__/）
        ├── composables/   #   useAlertSse（@microsoft/fetch-event-source）、useECharts、usePolling（含 __tests__/）
        ├── api/           #   http.js（Axios 拦截与 TraceId 提示，含 __tests__/）
        ├── utils/         #   wsClient.js（@stomp/stompjs 双向心跳）、echarts.js（按需引入）、metrics.js（含 __tests__/）
        ├── stores/ router/#   Pinia 认证状态与 Vue Router 权限守卫
        └── assets/geo/    #   济南主城区离线 GeoJSON
```

## 6. 接口文档

完整的接口说明、参数和在线调试见 **Swagger UI**（http://127.0.0.1:8080/swagger-ui/index.html）。除登录和健康检查外，所有 `/api/v1/**` 接口都要在请求头中携带 `Authorization: Bearer <token>`。

| Swagger 分组 | 路径前缀 | 说明 |
|-------------|----------|------|
| 1. 认证授权与健康检查 | `/api/v1/auth`、`/api/v1/health` | 登录、退出（令牌加入黑名单）、获取当前用户 |
| 2. 交通态势监控大屏 | `/api/v1/dashboard` | KPI 汇总、地图卡口、各区排名 |
| 3. 监测卡口与 CSV 数据管理 | `/api/v1/stations`、`/api/v1/records` | 卡口增删改查、历史曲线、CSV 导入 |
| 4. 短时交通流量预测与评估 | `/api/v1/predictions` | 单模型预测、三模型时空对比、历史记录 |
| 5. 拥堵预警与 AI 调度助手 | `/api/v1/alerts` | 工单、派单、处置；`ai-advice` / `ai-chat` 以 SSE 流式返回 |
| 6. 安全审计日志 | `/api/v1/audit-logs` | 仅 ADMIN |
| 7. 系统中间件与可观测性监控 | `/api/v1/system` | 中间件运行状态、JVM/HTTP/缓存/线程池/慢接口全景监控 |
| 8. 统计报表导出 | `/api/v1/reports` | CSV 导出 |
| 9. 用户与角色管理 | `/api/v1/users` | 仅 ADMIN |
| 10. 模拟实时采集引擎 | `/api/v1/simulator` | 详见 [docs/simulator.md](docs/simulator.md) |
| 11. 高并发流量上报网关 | `/api/v1/ingest` | 批量异步削峰上报（HTTP 202）与队列指标观测 |

实时推送：WebSocket 端点 `/ws`（STOMP 协议，CONNECT 帧需携带 JWT），订阅主题 `/topic/alerts`。

## 7. 核心模块说明

下表概括核心工程机制；完整的类职责、并发保护细节与指标定义见 [docs/architecture.md](docs/architecture.md)。

| 模块 | 核心实现与工程设计 | 验证数据与专项文档 |
|------|--------------------|-------------------|
| 短时预测与降级 | `ST_GRU`（ONNX 轻量时空残差 GRU，默认权重基于合成数据训练）、`MLP_NN`（`MLPRegressor` + 有界 TTL/LRU 预测缓存）与 `EWMA` 三模型 `/predict/compare-models` 全栈闭环；单模型保留 `LSTM` 别名并统一返回 `MLP_NN`；后端以 `RestClient` + `@CircuitBreaker` 保护，离线自动路由至 `LocalFallbackPredictor` 真实回测降级 | 详见 [docs/architecture.md](docs/architecture.md#1-短时交通流量预测与离线降级) |
| AI 调度助手 | 基于 Spring AI 1.0 `ChatClient` + `@Tool` 实时查库 + 独立 `aiSseExecutor` SSE 推流；前端基于 `@microsoft/fetch-event-source`（`openWhenHidden: true` + 异常阻断防重发）消费流；Resilience4j 熔断与 12 次/分限流，异常或无 Key 时降级至本地规则引擎 | 详见 [docs/architecture.md](docs/architecture.md#2-ai-调度助手与前端-sse-流式消费) |
| 分层与数据治理 | 11 个瘦 Controller → 11 个领域 Service → Mapper 清晰分层，全面使用强类型 DTO/VO 与 `PageResult<T>`；MyBatis-Plus 物理分页、Apache Commons CSV 200 条/批 `INSERT IGNORE` 导入与 `StreamingResponseBody` + `CSVPrinter` 流式导出（防公式注入） | 详见 [docs/architecture.md](docs/architecture.md#3-后端分层架构分页与-csv-读写治理) |
| 高并发读链路 | `uk_station_time` 索引 `O(1)` 聚合 SQL + 两级缓存（SingleFlight 防击穿、`evictEpoch` 防脏回写、±20% TTL 抖动防雪崩、Redis 故障秒级降级 Caffeine）+ 99%+ 零查库 JWT 状态缓存 | **v2.1.0 Docker 真实 `REDIS` 实测**：100 并发冷读 `852.38 QPS`（2.06x、P95 降 52.5%、回源 `100→1`）、500 热读 `1211.71 QPS`、命中率 `97.11%`；本地 `CAFFEINE_FALLBACK` 基线 `2033.02 QPS`（4.91x），见 [综合测试方案](docs/test_plan.md) 与 [压测报告](docs/benchmark_v1.6_report.md) |
| 高并发写与一致 | 4 组有界线程池舱壁隔离；`Semaphore(5000)` 整批原子背压 + 单写者 500ms/200 条去重排序攒批 Upsert；工单 `version` 乐观锁 CAS（冲突返 `409`）、`@Idempotent` 幂等防重与 `@RateLimit`（429 + `Retry-After`） | **v2.1.0 Docker 真实 `REDIS` 实测**：50×40 突发受理 `35,063.3 条/s`、端到端落库 `2,184.81 条/s`、乐观锁 20 并发 `1×200 + 19×409`、幂等 10 并发 `1×200 + 9×409`、零残留清理；本地 `CAFFEINE_FALLBACK` 基线见 [压测报告](docs/benchmark_v1.6_report.md) |
| 实时推送与仿真 | `AlertEventBus` 通过 Redis Stream（`MAXLEN ~ 10000` 裁剪，降级走本地事件）与 WebSocket STOMP（`@stomp/stompjs` 10s 双向心跳 + 指数退避重连）广播预警和 `TRAFFIC_UPDATED` 防抖刷新；内置可控模拟采集引擎便于端到端演示 | 详见 [docs/architecture.md](docs/architecture.md#6-实时推送模拟采集与前端模块化) 与 [docs/simulator.md](docs/simulator.md) |
| 追踪、监控与安全 | 最高优先级 `TraceIdFilter` + `MdcTaskDecorator` 跨 4 组线程池与 Python 透传；Micrometer/Prometheus 指标 + 大屏「📊 运行监控」抽屉；`prod` 安全基线（`ProdSecurityGuard` / CORS 白名单 / 关闭弱口令与公开 Swagger / 500 脱敏）与 `@AuditLog` 异步审计 | 详见 [docs/architecture.md](docs/architecture.md#7-全链路追踪可观测性与生产安全基线) |
| 演进与 CI/CD | Flyway（`baseline-on-migrate: true`）管理增量迁移；GitHub Actions 4-Job 并行校验后端/预测单测、前端 ESLint + Vitest + 生产构建与 Docker 多阶段镜像构建 | 见 [.github/workflows/ci.yml](.github/workflows/ci.yml) |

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

**PeMS08 公开数据集转换**（bash / PowerShell 通用）：

```bash
# 自测模式：自动生成样例数据，转换并校验
python scripts/convert_pems.py --demo

# 用内联映射把 PeMS 传感器编号转换为系统卡口编码
python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv --station-map "0=JN-001,1=JN-002,2=JN-003"

# 使用 JSON 映射文件，同时把 mph 换算为 km/h、把 5 分钟流量换算为小时流量
python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv --station-map station_map.json --speed-unit mph --flow-multiplier 12
```

## 9. 运行测试

**Linux / macOS（`bash`）**：

```bash
# 后端单元测试（164 项：TraceId/MDC/全局异常处理/AOP审计/Prometheus指标/SingleFlight/乐观锁/限流/幂等/异步削峰与强类型VO/降级真实回测/辅助特征清洗/模拟引擎等）
(cd backend && mvn test)

# 预测服务单元测试（24 项：含 ST_GRU ONNX 推理与降级上报、MLP LRU+TTL 缓存隔离、零值/越界特征清洗、LSTM 别名返回 MLP_NN、X-Trace-Id CRLF 清洗校验）
(cd predict-service && ./.venv/bin/python -m unittest discover -s tests -v)

# 前端代码规范检查、Vitest 单元测试（8 个测试文件 / 40 项）与生产构建检查
(cd frontend && npm run lint && npm run test && npm run build)

# 高并发压测验证（需后端已运行于 127.0.0.1:8080，压测后自动清理临时卡口 BENCH-TMP）
python3 scripts/benchmark_concurrency.py --mode full
```

**Windows（PowerShell）**：

```powershell
# 后端单元测试（164 项）
Push-Location backend; mvn test; Pop-Location

# 预测服务单元测试（24 项）
Push-Location predict-service; .\.venv\Scripts\python.exe -m unittest discover -s tests -v; Pop-Location

# 前端代码规范检查、Vitest 单元测试（8 个测试文件 / 40 项）与生产构建检查
Push-Location frontend; npm run lint; npm run test; npm run build; Pop-Location

# 高并发压测验证（需后端已运行于 127.0.0.1:8080）
python scripts/benchmark_concurrency.py --mode full
```

## 10. 常见问题

<details>
<summary><b>Docker 启动提示 80 端口被占用（Windows IIS 常见）</b></summary>

在 `.env` 中设置其他端口后重新启动即可，例如：

```dotenv
FRONTEND_PORT=8088
```

然后访问 `http://localhost:8088`。
</details>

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
# Windows PowerShell
Get-NetTCPConnection -LocalPort 8080 -State Listen | Select-Object OwningProcess
Stop-Process -Id <PID>
```

```bash
# Linux / macOS
lsof -i :8080
```
</details>

<details>
<summary><b>没有安装 Redis，会影响使用吗？</b></summary>

不会。后端检测到 Redis 不可用时会自动降级为 Caffeine 内存模式，当前模式可以在系统监控面板或 `/api/v1/system/middleware-status` 中查看。单机演示不需要 Redis。
</details>

<details>
<summary><b>AI 研判返回的是"本地规则引擎"内容，而不是 DeepSeek 的回答</b></summary>

可能的原因：① 没有配置 `DEEPSEEK_API_KEY`；② 连续调用失败触发熔断（30 秒后自动半开重试）；③ 超过每分钟 12 次的限流。可以在本机访问 http://127.0.0.1:8080/actuator/circuitbreakers 或打开大屏「📊 运行监控」抽屉查看熔断状态。
</details>

<details>
<summary><b>预测请求失败或很慢</b></summary>

确认预测服务已启动（本地模式访问 http://127.0.0.1:8001/health；Docker 模式执行 `docker compose ps` 检查 `utfp-predict-service` 状态）。连续失败会触发 `pythonPredict` 熔断，20 秒后自动半开重试并切换至本地降级曲线。
</details>

<details>
<summary><b>Windows 终端输出中文乱码</b></summary>

先执行 `chcp 65001` 切换到 UTF-8 代码页；一键启动脚本已经自动设置了输出编码。
</details>

## 11. 生产部署注意事项

项目已提供完整的 Docker Compose 五服务编排（含 Nginx 反向代理、SSE 无缓冲与 WebSocket Upgrade 配置，见 [4.2 方式一：Docker Compose 一键全栈启动](#42-方式一docker-compose-一键全栈启动推荐)）。部署到云主机或共享运维环境前，请注意：

1. **Docker Compose 部署与端口收口**：
   - 使用 `docker compose up -d --build` 拉起全栈，通过宿主机 `.env` 或编排平台注入强随机 `JWT_SECRET`、非默认 `MYSQL_PASSWORD` 及 `REDIS_PASSWORD`；
   - `docker-compose.yml` 默认仅将后端绑定到 `127.0.0.1:8080`（`BACKEND_BIND=127.0.0.1`），外网只能通过 Nginx 入口访问，避免绕过 Nginx `/actuator/` 的 `403` 拦截；
   - 生产环境如无需在宿主机本机直连后端，建议直接移除 `docker-compose.yml` 中 `backend.ports` 映射；若确需远程排查 `/actuator` 或 Swagger，推荐使用 **SSH 端口转发隧道**（`ssh -L 8080:127.0.0.1:8080 user@host`），不要将 `BACKEND_BIND` 暴露为 `0.0.0.0`。
2. **手动分离部署**：
   - 前端执行 `npm run build` 后将 `frontend/dist/` 托管至 Nginx，参考 [frontend/nginx.conf](frontend/nginx.conf) 配置 `/api/`、SSE `/api/v1/alerts/`、WebSocket `/ws` 及屏蔽 `/actuator`；
   - Spring Boot 后端默认监听 `0.0.0.0:8080`，手动分离部署时务必配置 `--server.address=127.0.0.1`（或 `SERVER_ADDRESS=127.0.0.1`）或通过系统防火墙/云安全组禁止公网直连 `8080` 与预测服务 `8001`；
   - 预测服务通过 `uvicorn main:app --host 127.0.0.1 --port 8001`（跨机部署时绑定内网 IP）启动，由 `PREDICT_SERVICE_URL` 指向。
3. **生产 `prod` Profile 安全基线与加固**：
   - **激活 `prod` Profile**：生产环境务必设置 `SPRING_PROFILES_ACTIVE=prod`，自动加载 [application-prod.yml](backend/src/main/resources/application-prod.yml) 并启用以下安全基线：
     - **强 `JWT_SECRET` 启动强校验**：`utfp.security.reject-default-jwt-secret=true`，`ProdSecurityGuard` 在启动期拒绝空密钥、内置默认演示密钥及长度不足 32 字节（HS256 最低要求）的弱密钥，不满足直接阻断启动；
     - **精确 CORS / WebSocket 白名单**：通过 `CORS_ALLOWED_ORIGINS` 配置受信任前端域名白名单（逗号分隔，如 `https://traffic.example.com`），不再默认放行 `*`；HTTP CORS（`SecurityConfig`）与 WebSocket STOMP 端点（`WebSocketConfig`）共用该白名单，若仍含 `*`，`ProdSecurityGuard` 会输出显式安全告警。**注意**：`docker-compose.yml` 为兼顾本地一键演示对 `CORS_ALLOWED_ORIGINS` 设有 `${CORS_ALLOWED_ORIGINS:-*}` 兜底，使用 Docker Compose 激活 `SPRING_PROFILES_ACTIVE=prod` 时，务必在 `.env` 中显式填写受信任域名白名单以覆盖默认通配符；
     - **关闭默认弱口令自动初始化**：`utfp.init.seed-default-users=false`，`DataInitializer` 跳过自动创建 `admin/admin123` 与 `dispatcher/123456`，避免生产库被写入默认弱口令；若沿用已有库，上线前务必修改默认账号密码并为 MySQL 配置最小权限专用账号；
     - **关闭公开 Swagger / OpenAPI**：`springdoc.api-docs.enabled=false`、`springdoc.swagger-ui.enabled=false`、`utfp.docs.public-enabled=false`，同时 [frontend/nginx.conf](frontend/nginx.conf) 在网关层对 `/actuator*`、`/swagger-ui*`、`/v3/api-docs*` 统一返回 `403` 并下发 `X-Content-Type-Options` / `X-Frame-Options` / `Referrer-Policy` 安全响应头；
   - **运维端点与异常脱敏**：`/actuator/health` 默认配置 `show-details: when-authorized`，`/actuator/prometheus` 与 `/actuator/metrics/**` 要求 `ADMIN` 角色；`GlobalExceptionHandler` 对 500 内部异常统一返回脱敏提示与 `traceId`，仅在后端日志打印完整堆栈。

## 12. 相关文档与声明

### 相关文档

- [核心工程架构与实现细节](docs/architecture.md)
- [综合测试方案与实测记录](docs/test_plan.md)
- [高并发压测量化对比报告 (v1.6)](docs/benchmark_v1.6_report.md)
- [模拟实时采集引擎说明](docs/simulator.md)
- [需求分析与系统设计说明书](docs/design/需求分析与系统设计说明书.md)（设计阶段文档，最终模型实现以本 README 与代码为准）
- [项目设计方案](docs/design/project_design_plan.md)（设计阶段文档，最终模型实现以本 README 与代码为准）

### 协议与第三方数据声明

- **项目声明**：本项目为软件项目开发实战的课程设计项目，**暂未声明开源协议（All Rights Reserved）**，仅供学习、研究与课程评审参考。
- **地图地理数据**：[frontend/src/assets/geo/jinan.json](frontend/src/assets/geo/jinan.json) 济南主城区行政区划 GeoJSON 数据来源于**高德地图开放平台 / DataV GeoAtlas**，仅供本地学习与界面演示使用，不随本项目代码对外授权。
- **交通数据集致谢**：PeMS08 数据来自美国加州交通局 Caltrans Performance Measurement System（PeMS，https://pems.dot.ca.gov/），整理后的基准版本由 Guo et al. 在 *Attention Based Spatial-Temporal Graph Convolutional Networks for Traffic Flow Forecasting*（AAAI 2019）中发布。系统内置的济南卡口流量种子数据为演示用的模拟数据。
