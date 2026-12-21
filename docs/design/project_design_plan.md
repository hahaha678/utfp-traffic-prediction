# 选题与系统总体设计方案

## 1. 项目基本信息
- **项目名称**：基于 Web 的城市交通流量监测与短时预测系统
- **英文简称**：Urban Traffic Flow Monitoring & Short-term Prediction System (UTFP)
- **真实应用场景**：面向城市交通指挥中心调度员与交通数据分析人员，解决传统路况监控“只看现状、滞后处置”的痛点，实现从**路网监测 → 短时流量预测 → 自动拥堵预警 → 人工调度处置**的完整业务闭环。
- **核心技术栈**：
  - **前端**：Vue 3 + Vite + Element Plus + ECharts（含 GeoJSON 城市行政区/站点态势地图）+ Axios / SSE 流式接收
  - **业务后端**：Java 17 + Spring Boot 3 + MyBatis-Plus + Spring Security / JWT（BCrypt 密码加密）+ MySQL 8
  - **算法预测微服务**：Python 3 + FastAPI + PyTorch / Scikit-learn / NumPy（轻量时序模型与基线算法对比，负责精准数值预测）
  - **大模型智能决策引擎（特色创新）**：接入 **DeepSeek API**（OpenAI 兼容 REST/SSE 接口，后端安全托管 API Key 并支持断网本地模板降级），实现拥堵研判与疏导预案生成

---

## 2. 系统总体架构

系统采用**前后端分离 + “数值预测模型 & 大语言模型”双引擎解耦**的架构设计：Spring Boot 专注高可靠的企业级业务与安全鉴权，Python 微服务专注精确时空序列预测与误差评估，DeepSeek API 专注非结构化交通态势研判与疏导建议生成，充分体现“复杂工程特点”与前沿技术融合。

```mermaid
flowchart LR
    U["用户浏览器 (调度员 / 管理员)"] -->|HTTPS / REST & SSE| FE["Vue 3 前端应用 (Element Plus + ECharts地图)"]
    FE -->|JWT 鉴权请求| BE["Spring Boot 业务后端 (权限 / 监测 / 预警 / AI编排)"]
    BE -->|MyBatis-Plus 预编译防注入| DB[("MySQL 数据库")]
    BE -->|HTTP JSON 数值预测| PY["Python 预测微服务 (FastAPI + 轻量时序模型)"]
    PY -->|返回预测曲线与 MAE/RMSE| BE
    BE -->|安全代理调用 + 降级兜底| LLM["DeepSeek API (AI 调度副驾驶)"]
    LLM -->|流式返回拥堵成因与疏导预案| BE
```

---

## 3. 核心功能模块设计（5 大模块）

### 模块一：交通态势可视化监控大屏（首页）
- **城市监测地图**：基于 ECharts + 城市 GeoJSON（如济南市各区县）展示 12～20 个主干道卡口站点分布，按当前拥堵等级（畅通/缓行/拥堵）以绿、黄、红三色动态标识，拥堵点自动触发涟漪告警动效。
- **核心指标卡片**：实时汇总今日总车流量、全网平均车速、当前拥堵卡口数、待处理预警数。
- **联动图表**：支持点击地图上任意卡口，联动展示该路口近 24 小时车流量/车速变化折线图与各区拥堵排名柱状图。

### 模块二：短时交通流量预测与模型评估（核心亮点）
- **在线预测任务**：用户选择目标卡口、历史窗口（如过去 24 小时）、预测步长（未来 1～6 个时段，每 15/30 分钟一段）及预测模型。
- **多模型对比**：支持在页面切换并对比两种预测方法：
  1. **深度学习/机器学习模型**（Python 侧轻量级 MLP / LSTM 时序回归模型，融合邻近卡口空间特征）；
  2. **经典时序基线算法**（加权滑动平均 / 指数平滑）。
- **可视化与学术指标评估**：同屏绘制“历史实测曲线 vs 预测曲线”，并在回测模式下自动计算并展示 **MAE（平均绝对误差）、RMSE（均方根误差）、MAPE（平均绝对百分比误差）**。

### 模块三：拥堵阈值预警与 DeepSeek「AI 调度副驾驶」（特色创新）
- **自动触发规则**：可按卡口配置车流量上限与平均车速下限；当实时录入或预测流量突破阈值时，自动生成预警工单（区分“实时拥堵预警”与“预测前瞻预警”）。
- **AI 拥堵研判与疏导预案生成**：在预警详情或态势大屏点击“AI 生成疏导预案”，Spring Boot 自动组装该卡口近几小时实测数据、Python 模型预测结果及周边站点路况作为结构化上下文（Prompt），调用 **DeepSeek API** 流式生成包含**拥堵成因研判、信号灯配时建议、警力疏导方案**的决策建议，并支持一键采纳写入工单。
- **高可用容错与安全机制**：API Key 严格保存在后端环境变量/配置中（绝不暴露给前端）；当无外网或未配置 Key 时，后端自动平滑降级至本地规则引擎生成标准预案，确保答辩演示 100% 稳定。
- **调度处置闭环**：调度员审核或微调 AI 建议后标记工单完结，留存完整处置记录。

### 模块四：路网站点与历史流量数据管理
- **卡口信息管理**：监测站点的增删改查（含所属区县、道路名称、经纬度坐标、限速/阈值配置）。
- **批量数据导入导出**：支持通过标准 CSV 模板批量导入历史交通监测数据（校验脏数据并防重复），以及一键导出统计报表。

### 模块五：系统权限与安全审计（对应报告第 5 章工程伦理）
- **认证与鉴权**：基于 JWT 无状态令牌 + RBAC 角色控制（`ADMIN` 系统管理员 / `DISPATCHER` 交通调度员）。
- **安全与伦理实践**：用户密码使用 **BCrypt** 加盐哈希存储（绝不明文存库）；全链路使用 MyBatis-Plus 参数化预编译防范 **SQL 注入**；DeepSeek API 密钥仅由后端托管并对发往外部大模型的数据做脱敏汇总（不含敏感个人隐私与精确车牌）；记录关键操作日志保障数据可追溯。

---

## 4. 数据库核心设计（5 张核心表）

```mermaid
erDiagram
    SYS_USER ||--o{ CONGESTION_ALERT : "处理"
    SYS_USER ||--o{ PREDICTION_TASK : "发起"
    ROAD_STATION ||--o{ TRAFFIC_RECORD : "采集"
    ROAD_STATION ||--o{ PREDICTION_TASK : "预测目标"
    ROAD_STATION ||--o{ CONGESTION_ALERT : "触发"

    SYS_USER {
        bigint id PK
        varchar username "登录账号"
        varchar password_hash "BCrypt加密密码"
        varchar role "ADMIN / DISPATCHER"
        varchar real_name "真实姓名"
        datetime created_at
    }

    ROAD_STATION {
        bigint id PK
        varchar station_code "卡口编号"
        varchar station_name "卡口/路段名称"
        varchar district "所属行政区"
        decimal longitude "经度"
        decimal latitude "纬度"
        int flow_threshold "拥堵流量阈值"
        decimal speed_threshold "拥堵车速阈值"
    }

    TRAFFIC_RECORD {
        bigint id PK
        bigint station_id FK
        datetime record_time "采集时间"
        int flow_count "车流量(辆/时段)"
        decimal avg_speed "平均车速(km/h)"
        tinyint congestion_level "0畅通 1缓行 2拥堵"
    }

    PREDICTION_TASK {
        bigint id PK
        bigint station_id FK
        bigint user_id FK
        varchar model_name "LSTM / MLP / EWMA"
        int horizon_steps "预测步长"
        json predicted_series "预测结果JSON"
        decimal mae "MAE误差"
        decimal rmse "RMSE误差"
        datetime created_at
    }

    CONGESTION_ALERT {
        bigint id PK
        bigint station_id FK
        varchar alert_type "REALTIME / PREDICTED"
        tinyint severity "1一般 2严重"
        varchar message "预警详情"
        text ai_advice "DeepSeek生成的疏导预案"
        tinyint status "0待处理 1已处理"
        bigint handler_id FK
        varchar handle_note "处置说明"
        datetime created_at
    }
```

---

## 5. 按团队人数灵活分工参考

等刘杰老师确认分组人数后，可直接按如下方式拆分任务：

| 人数规模 | 分工建议 |
| :--- | :--- |
| **1 人独立** | 精简掉次要辅助配置页，聚焦 5 大核心主流程跑通（我可全程辅助编码与报告排版） |
| **2–3 人小组** | 成员 A：Spring Boot 后端 + 数据库设计；成员 B：Vue 3 前端 + ECharts 地图大屏；成员 C：Python 预测微服务 + 测试与报告撰写（2人时合并 B/C 或 A/C） |
| **4–5 人小组** | 拆分为：需求与数据库/接口负责人、Spring Boot 业务后端、Vue 地图与大屏可视化、Python 时空预测模型与数据集准备、测试部署与项目报告/答辩 PPT |

---

## 6. 1.5 周（10 天）推进节奏

- **第 1–2 天（定题与设计）**：导师确认分组与题目 → 环境检查 → 敲定数据库建表 SQL 与 API 接口文档。
- **第 3–5 天（核心开发）**：搭建 Spring Boot 基础框架与鉴权 → 实现卡口/流量/预警业务接口 → 搭建 Python 预测微服务并完成联调。
- **第 6–7 天（前端可视化）**：完成 Vue 3 登录、交通态势地图大屏、短时预测对比页、预警处置页及数据管理页。
- **第 8 天（测试与部署）**：构造真实感数据集、执行功能与接口测试（附 Postman/浏览器测试截图）、整理一键启动脚本。
- **第 9–10 天（文档与答辩）**：严格按照学院 `.doc` 模板完成 5 章正文、三线表、E-R 图与流程图排版，演练系统演示与答辩提问。
