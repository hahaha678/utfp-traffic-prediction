# 基于 Web 的城市交通流量监测与短时预测系统 (UTFP)

前后端分离 + **Spring AI 1.0（DeepSeek + `@Tool` 业务查库 + 多轮追问）** + **Redis/Caffeine 两级缓存与分布式锁** + **Resilience4j 熔断限流** + **WebSocket (STOMP) / Redis Stream 实时预警推送** 的企业级智能交通平台。

## 1. 目录结构

```text
utfp-project/
├── sql/
│   ├── init_schema.sql        # 6 张核心表建表脚本 (MySQL 8.0+)
│   ├── seed_data.sql          # 初始化数据 (2账号 + 8济南卡口 + 768条15分钟流量记录 + 4条预警)
│   └── sample_import.csv      # 测试“CSV 批量导入”功能的标准样例文件
├── predict-service/           # Python FastAPI 短时预测微服务 (端口 8001)
│   ├── main.py                # FastAPI 入口 (/health, /predict/short-term, /predict/compare)
│   ├── models/mlp_nn_model.py # 轻量一阶残差时序神经网络 (支持空间邻站融合)
│   ├── models/ewma_model.py   # 经典双指数平滑基线算法
│   └── utils/metrics.py       # MAE / RMSE / MAPE 误差指标计算
├── backend/                   # Java Spring Boot 3 业务后端 (端口 8080)
│   ├── pom.xml                # Spring Boot 3.4.5 + Spring AI 1.0 + Redis + Resilience4j + WebSocket + Swagger
│   └── src/main/java/com/utfp/traffic/
│       ├── ai/                # TrafficAiTools (Spring AI @Tool 实时查库工具集)
│       ├── client/            # PythonPredictClient & DeepSeekClient (Spring AI ChatClient + 熔断限流 + 降级)
│       ├── infra/             # CacheAndLockService (Redis/Caffeine 缓存/JWT黑名单/锁) & AlertEventBus (Redis Stream + WS)
│       ├── config/            # SecurityConfig + WebSocketConfig + OpenApiConfig (Swagger) + DataInitializer
│       ├── controller/        # Auth / Dashboard / Station / Prediction / Alert / AuditLog / SystemStatus
│       └── security/          # JwtUtil & JwtAuthFilter (含黑名单拦截)
└── frontend/                  # Vue 3 + Vite + Element Plus + ECharts 前端 (端口 5173)
    └── src/
        ├── assets/geo/jinan.json  # 济南主城区精细离线 GeoJSON 地图数据
        ├── utils/wsClient.js      # 原生 WebSocket STOMP 实时预警订阅客户端
        └── views/                 # Login / Dashboard / Predict / Alerts (含多轮AI追问) / Stations / AuditLogs
```

## 2. 快速启动指南（共 4 步）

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
