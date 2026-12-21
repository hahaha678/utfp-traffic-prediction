# 基于 Web 的城市交通流量监测与短时预测系统 (UTFP v1.2.0)

前后端分离 + **Spring AI 1.0（DeepSeek + `@Tool` 业务查库 + 多轮追问）** + **Redis/Caffeine 两级缓存与分布式锁** + **Resilience4j 熔断限流** + **WebSocket (STOMP) / Redis Stream 实时推送** + **模拟实时采集引擎（Traffic Stream Simulator）** 的企业级智能交通平台。

## 1. 目录结构

```text
utfp-project/
├── start_dev.ps1              # Windows 一键并发启动三端服务脚本（自动加载 .env）
├── .env.example               # 环境变量配置模板（本地复制为 .env 填入密钥，已 gitignore）
├── sql/
│   ├── init_schema.sql        # 6 张核心表建表脚本 (MySQL 8.0+)
│   ├── seed_data.sql          # 初始化数据 (2账号 + 8济南卡口 + 768条15分钟流量记录 + 4条预警)
│   └── sample_import.csv      # 测试“CSV 批量导入”功能的标准样例文件
├── scripts/
│   └── convert_pems.py        # 公开交通基准数据集 PeMS08 -> 系统 CSV 转换脚本
├── predict-service/           # Python FastAPI 短时预测微服务 (端口 8001)
│   ├── main.py                # FastAPI 入口 (/health, /predict/short-term, /predict/compare)
│   ├── models/mlp_nn_model.py # 轻量一阶残差时序神经网络 (支持空间邻站融合)
│   ├── models/ewma_model.py   # 经典双指数平滑基线算法
│   └── utils/metrics.py       # MAE / RMSE / MAPE 误差指标计算
├── backend/                   # Java Spring Boot 3.4.5 业务后端 (端口 8080，兼容 JDK 21~25)
│   ├── pom.xml                # Spring Boot 3.4.5 + Spring AI 1.0 + Redis + Resilience4j + WebSocket + Swagger
│   └── src/main/java/com/utfp/traffic/
│       ├── ai/                # TrafficAiTools (Spring AI @Tool 实时查库工具集)
│       ├── client/            # PythonPredictClient & DeepSeekClient (Spring AI ChatClient + 熔断限流 + 降级)
│       ├── infra/             # CacheAndLockService (Redis/Caffeine 缓存/JWT黑名单/锁) & AlertEventBus (Redis Stream + WS，含 publishTrafficUpdated)
│       ├── config/            # SecurityConfig + WebSocketConfig (STOMP JWT鉴权) + SpringAiConfig + OpenApiConfig
│       ├── service/           # TrafficSimulatorService (单线程定时调度、双峰动量仿真、防重预警、追踪ID精准回滚)
│       ├── controller/        # Auth / Dashboard / Station / Prediction / Alert / AuditLog / SystemStatus / Report / User / Simulator (共 10 个控制器、37 个 REST 接口)
│       └── security/          # JwtUtil & JwtAuthFilter (含黑名单拦截与账号状态/角色实时核验)
└── frontend/                  # Vue 3 + Vite + Element Plus + ECharts 5 前端 (端口 5173)
    └── src/
        ├── assets/geo/jinan.json  # 济南主城区精细离线 GeoJSON 地图数据
        ├── utils/wsClient.js      # 原生 WebSocket STOMP 实时推送订阅客户端（携带 JWT 帧鉴权，分发 utfp-alert-event）
        └── views/                 # Login / Dashboard (含各区拥堵排名与模拟实时采集控制台) / Predict / Alerts (含多轮AI追问与导出) / Stations (含导出) / Users / AuditLogs
```

## 2. 快速启动方式

### 方式一：Windows 一键启动（推荐）
1. 在 MySQL 8.0 中依次执行 `sql/init_schema.sql` 与 `sql/seed_data.sql`。
2. 复制 `.env.example` 为 `.env`，填入本地 `MYSQL_PASSWORD` 及可选的 `DEEPSEEK_API_KEY`（留空自动走本地专家规则引擎兜底）。
3. 在项目根目录执行：
```powershell
.\start_dev.ps1
```
脚本会自动检查端口与环境，并弹出 3 个终端窗口启动预测微服务（`:8001`）、Spring Boot 后端（`:8080`）和 Vue 前端（`:5173`）。
- 前端访问地址：`http://localhost:5173`
- 在线交互式 Swagger 文档：`http://127.0.0.1:8080/swagger-ui/index.html`
- Python 算法服务文档：`http://127.0.0.1:8001/docs`

### 第一步：初始化 MySQL 数据库
在 Navicat / MySQL Workbench / 命令行中依次执行：
1. `sql/init_schema.sql`（创建 `utfp_traffic` 库与 6 张表）
2. `sql/seed_data.sql`（写入 8 个济南卡口与 768 条历史流量记录）

命令行示例（Windows PowerShell）：
```powershell
mysql -u root -p < sql/init_schema.sql
mysql -u root -p < sql/seed_data.sql
```

### 第二步：启动 Python 预测微服务（端口 `8001`）
```powershell
cd predict-service
.\.venv\Scripts\python.exe main.py
```
浏览器访问 `http://127.0.0.1:8001/health` 返回 `{"status":"UP"}` 即正常。

### 第三步：启动 Spring Boot 业务后端（端口 `8080`）
在启动前通过环境变量指定你的本地 MySQL 密码（以及可选的 DeepSeek API Key；**不填 Key 也能自动使用本地降级规则引擎正常运行**）：
```powershell
cd backend
$env:MYSQL_PASSWORD="你的MySQL密码"
# 可选：接入真实 DeepSeek API
# $env:DEEPSEEK_API_KEY="sk-xxxxxxxxxxxxxxxx"
mvn spring-boot:run
```

### 第四步：启动 Vue 3 前端（端口 `5173`）
```powershell
cd frontend
npm run dev
```
打开浏览器访问 `http://localhost:5173`，使用默认账号登录体验：
- 管理员账号：`admin` / `admin123`
- 调度员账号：`dispatcher` / `123456`

## 3. 模拟实时采集引擎（Traffic Stream Simulator）

为便于演示“实时路况演进—自动触发预警—大屏无感联动刷新”的完整链路，系统内置可开关的模拟实时采集引擎（Swagger 分组：`10. 模拟实时采集引擎`，全系统共 **41 个接口**：Spring Boot 37 个 REST + 1 个 WebSocket STOMP + Python FastAPI 3 个）：

- **后端核心实现**：
  - `TrafficSimulatorService`：基于单线程 `ScheduledExecutorService` 驱动（默认不自启，上限 `maxTicks=200` 轮自动停止）；每轮按 **+15 分钟逻辑时钟**为全网启用卡口执行双峰动量平滑流量/车速/占有率仿真，复用 `StationController.evaluateCongestionLevel` 判定拥堵等级，并按需生成防重复待处理 `REALTIME` 预警；内存精准追踪本次模拟产生的 `simulatedRecordIds` 与 `simulatedAlertIds`，支持一键无损清理（完整保留初始种子数据与手动导入 CSV 数据）。
  - `SimulatorController`：提供 5 个受全局 JWT 鉴权保护的接口（`ADMIN` 与 `DISPATCHER` 均可操作）；`start` / `stop` / `step` / `reset` 均写入 `sys_audit_log`（`START_SIMULATOR` / `STOP_SIMULATOR` / `STEP_SIMULATOR` / `RESET_SIMULATOR`）。
  - `AlertEventBus.publishTrafficUpdated`：每轮采集或重置清理缓存后，复用 WebSocket `/topic/alerts` 广播 `TRAFFIC_UPDATED` 事件；前端大屏监听 `utfp-alert-event` 执行 **300ms 防抖原地平滑刷新**，不丢失当前选中卡口与地图缩放视角。
- **接口清单**：
  - `GET /api/v1/simulator/status`：查询模拟引擎运行状态、虚拟时刻、累计采集与追踪清理统计。
  - `POST /api/v1/simulator/start`：启动定时采集（可选请求体 `{"intervalSeconds":5,"generateAlerts":true}`，间隔 2~60 秒，默认 5 秒）。
  - `POST /api/v1/simulator/stop`：暂停/停止定时采集任务。
  - `POST /api/v1/simulator/step`：手动单步推进 1 轮（+15 分钟，可选请求体 `{"generateAlerts":true}`）。
  - `POST /api/v1/simulator/reset`：停止定时任务并精准回滚清理本次模拟追踪的流量记录与预警工单，清空大屏缓存并广播刷新事件。
