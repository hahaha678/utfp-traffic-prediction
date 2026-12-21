# 基于 Web 的城市交通流量监测与短时预测系统 (UTFP)

前后端分离 + “本地时序神经网络预测 & DeepSeek AI 调度副驾驶”双引擎交通监控平台。

## 1. 目录结构

```text
utfp-project/
├── sql/
│   ├── init_schema.sql        # 6 张核心表建表脚本 (MySQL 8.0+)
│   ├── seed_data.sql          # 初始化数据 (2账号 + 8济南卡口 + 768条15分钟流量记录 + 4条预警)
│   └── sample_import.csv      # 测试“CSV 批量导入”功能的标准样例文件
├── predict-service/           # Python FastAPI 短时预测微服务 (端口 8001)
│   ├── main.py                # FastAPI 入口 (/health, /predict/short-term)
│   ├── models/mlp_nn_model.py # 轻量时序神经网络 (滑动窗口 + 周期时间编码 + MLP)
│   ├── models/ewma_model.py   # 经典双指数平滑基线算法
│   └── utils/metrics.py       # MAE / RMSE / MAPE 误差指标计算
├── backend/                   # Java Spring Boot 3 业务后端 (端口 8080)
│   ├── pom.xml                # Spring Boot 3.4.5 + MyBatis-Plus + Security + JJWT
│   └── src/main/java/com/utfp/traffic/
│       ├── client/            # PythonPredictClient (含降级) & DeepSeekClient (SSE + 本地降级)
│       ├── config/            # SecurityConfig + DataInitializer (自动确保默认账号可用)
│       ├── controller/        # Auth / Dashboard / Station / Prediction / Alert
│       ├── entity/ & mapper/  # 6 张核心表实体与 MyBatis-Plus Mapper
│       └── security/          # JwtUtil & JwtAuthFilter
└── frontend/                  # Vue 3 + Vite + Element Plus + ECharts 前端 (端口 5173)
    └── src/
        ├── assets/geo/jinan.json  # 济南主城区离线 GeoJSON 地图数据
        └── views/                 # Login / Dashboard / Predict / Alerts / Stations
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
