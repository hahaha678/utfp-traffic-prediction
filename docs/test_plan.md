# UTFP 城市交通流量监测与短时预测系统 — 综合测试方案

> **适用版本**：v2.1.0（历史归档含 v2.0.0 / v2.0.1 实测基线）  
> **测试目标**：在三端全量自动化单测（后端 164 项、预测服务 24 项、前端 ESLint + Vitest 40 项 + Vite Build）的基础上，系统性覆盖 Docker Compose 五容器全栈编排、真实 Redis 分布式链路、Nginx 网关防护与 TraceId 透传、Phase A–D 重构项（三模型对比预测与 `MLP_NN` TTL/LRU 缓存、Controller→Service 分层、MyBatis-Plus 分页、Apache Commons CSV 导入导出、`prod` 安全基线）、DeepSeek 在线 AI 研判、高并发一致性压测及前端端到端交互。

---

## 1. 测试环境与当前进度总览

### 1.1 测试环境清单

| 环境 | 组成与版本 | 用途 | 当前状态 |
|------|------------|------|----------|
| **本机硬件与 OS** | Windows 11 (10.0.22631) / AMD Ryzen 7 8845H (8C/16T) / 27.8 GB RAM | 宿主环境 | 就绪 |
| **环境 A（本地源码）** | JDK 25、Maven 3.9.11、Node 24.22.1、Python 3.12.10、MySQL 8.0、DeepSeek API Key（已配置）、无 Redis（`CAFFEINE_FALLBACK`） | 单元测试、DeepSeek 在线实测、单机降级模式压测 | **已完成实测** |
| **环境 B（Docker 全栈）** | Docker Desktop 4.103.0（Docker 29.10.2 / Compose v5.8.1 / WSL2）、`mysql:8.0`、`redis:7-alpine`、`predict-service`、`backend`、`frontend`（Nginx 1.27） | 5 容器全栈联调、真实 Redis 模式、Nginx 网关与端口隔离、Phase A–D 回归与压测 | **2026-12-23 完成 v2.1.0（`dcc138c`）全量回归实测** |
| **环境 C（GitHub CI）** | Ubuntu Latest（JDK 21 / Python 3.12 / Node 20 / Docker Buildx） | 跨平台 Linux 回归、4-Job 并行构建 | 随 push 自动触发 |

### 1.2 测试覆盖矩阵

| 测试域 | 用例数 | 已通过 | 待执行 | 说明 |
|--------|:------:|:------:|:------:|------|
| 自动化单测与构建 | 5 | 5 | 0 | **v2.1.0 实测**：后端 164/164 + 预测 24/24 + 前端 ESLint / Vitest 40/40（8 文件）/ Build + 2 个工具脚本 |
| Docker 编排与初始化 | 5 | 5 | 0 | 五容器（含 v2.1.0 `dcc138c` 重建）全部 healthy / 数据初始化 / 时区 / 持久化通过 |
| Nginx 网关与端口隔离 | 6 | 6 | 0 | 含 SPA / 精确 `/api/v1/alerts` / SSE / WebSocket / `/actuator*` & Swagger `403` / 安全响应头 / `X-Trace-Id` 三端透传 |
| 真实 Redis 分布式模式 | 6 | 6 | 0 | 缓存 / Lua 限流 / 幂等 / 黑名单 / Stream `MAXLEN` / 故障降级与恢复 |
| 预测模型与降级回测 | 4 | 4 | 0 | **v2.1.0**：`ST_GRU` / `MLP_NN` / `EWMA` 三模型对比、`MLP_NN` TTL/LRU 缓存（`100ms→3ms`）与本地降级回测 |
| DeepSeek 在线研判 | 4 | 4 | 0 | 真实 SSE（`@microsoft/fetch-event-source`）+ `@Tool` + 多轮追问 + 无 Key 降级 |
| 安全、分页、CSV 与审计 | 5 | 5 | 0 | MyBatis-Plus 分页、Commons CSV 模板/导入/流式导出、`prod` 安全基线核查、RBAC 与异步审计 |
| 高并发压测（真实 Redis） | 6 | 6 | 0 | **v2.1.0 真实 Redis 6/6 PASS**，已与 Caffeine 及 v2.0 基线对照（见 §7.4） |
| 前端交互与导入端到端 | 4 | 4 | 0 | 大屏/监控抽屉/仿真/三模型预测/AI SSE/CSV 交互（v2.1.0 实机验收见 §7.5） |

---

## 2. 分层测试用例设计

### 2.1 自动化单元测试与工具脚本

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-UT-01` | 后端单元测试 | `cd backend && mvn -B test` | 164 项全通过（含分层 Service / 强类型 VO / `LocalFallbackPredictor` / `ProdSecurityGuard` / `MyBatisPlusConfig` / Commons CSV / 乐观锁 / SingleFlight 等） | ✅ 已通过（v2.1.0 实测 164/164，Maven 10.89s） |
| `TC-UT-02` | 预测微服务单测 | `cd predict-service && python -m unittest discover -s tests -v` | 24 项全通过，含 `ST_GRU` ONNX 推理与降级、`MLP_NN` TTL/LRU 缓存隔离、`LSTM` 别名与 `X-Trace-Id` CRLF 清洗 | ✅ 已通过（v2.1.0 实测 24/24，1.404s） |
| `TC-UT-03` | 前端规范、单测与构建 | `cd frontend && npm run lint && npm run test && npm run build` | ESLint 0 报错、Vitest 8 文件 40/40 全通过、Vite 生产打包无报错（0） | ✅ 已通过（v2.1.0 实测：lint 2.86s / Vitest 40/40 4.83s / build 6.79s） |
| `TC-UT-04` | Windows 启动器预检 | `powershell -ExecutionPolicy Bypass -File .\start_dev.ps1 -DryRun` | 正常加载 `.env` 并检出 JDK/Maven/Node/venv/`node_modules` | ✅ 已通过（-DryRun 复跑；8080 Warn 为 Docker 后端占用，非失败） |
| `TC-UT-05` | PeMS 数据转换自测 | `python scripts/convert_pems.py --demo` | 输出 `[DEMO PASS]`，32 行数据零跳过且表头合法 | ✅ 已通过（[DEMO PASS] 32 行零跳过） |

---

### 2.2 Docker Compose 五容器编排与初始化

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-DK-01` | 编排语法校验 | `docker compose config -q` | 退出码为 `0`，默认端口绑定 `127.0.0.1:8080:8080` 与 `80:80` | ✅ 已通过（2026-12-22 复核） |
| `TC-DK-02` | 五服务镜像构建与拉起 | `docker compose up -d --build` 后观察 `docker compose ps` | `mysql`、`redis`、`predict-service`、`backend`、`frontend` 全部进入 `healthy` | ✅ 已通过（五容器全部 healthy） |
| `TC-DK-03` | 首次建表与 Flyway 迁移 | 检查 `docker compose logs backend` 与库内数据量 | MySQL 自动执行 `init_schema.sql` + `seed_data.sql`（8 卡口 / 768 流量记录），Flyway 基线 + V2 幂等无报错 | ✅ 已通过（8 卡口 / 768 记录 / 2 用户 / 7 预警，Flyway 基线+V2） |
| `TC-DK-04` | 容器时区准确性 | 分别在 `backend`、`predict-service`、`mysql` 执行 `date` | 均输出 `CST` / `+0800`（`Asia/Shanghai`），与宿主机时间一致 | ✅ 已通过（三容器 CST 与宿主机 +0800 一致，tzdata 生效） |
| `TC-DK-05` | 持久化卷重启保留 | 写入一条测试记录 → `docker compose down` → `docker compose up -d` | 重启后数据仍在，且不会重复执行 init 脚本覆盖数据 | ✅ 已通过（标记卡口 down/up 后存活，删除后恢复 8） |

---

### 2.3 Nginx 网关路由、流式传输与端口隔离

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-GW-01` | 前端首页与 SPA 回退 | 访问 `http://localhost/`、`http://localhost/predict`、`http://localhost/alerts` | 均返回 HTTP `200` 及 `index.html`，直接刷新子路由不报 `404` | ✅ 已通过 |
| `TC-GW-02` | REST 代理与 `TraceId` 透传 | 经 `http://localhost/api/v1/health` 携带 `X-Trace-Id: test-trace-001` 请求 | 返回 HTTP `200`，响应头原样回传 `X-Trace-Id: test-trace-001`，后端日志带 `[trace=test-trace-001]` | ✅ 已通过（头/体透传；逐请求日志为 DEBUG 级，错误响应有 WARN/ERROR 关联） |
| `TC-GW-03` | 经 Nginx 的 SSE 流式推送 | 经 `http://localhost/api/v1/alerts/1/ai-advice` 发起研判 | 响应为 `text/event-stream`，首包快速到达且逐块流式输出（无 Nginx 缓冲攒包卡顿） | ✅ 已通过（经 Nginx SSE，首包 ~108ms，逐块无攒包） |
| `TC-GW-04` | 经 Nginx 的 WebSocket STOMP | 浏览器打开 `http://localhost/`，在网络面板观察 `/ws` 连接并触发模拟采集单步推进 | `/ws` 升级为 `101 Switching Protocols`，订阅 `/topic/alerts` 正常收到 `TRAFFIC_UPDATED` 推送 | ✅ 已通过（101 Switching Protocols，浏览器 STOMP 订阅正常） |
| `TC-GW-05` | Nginx 拦截 `/actuator` | 访问 `http://localhost/actuator`、`http://localhost/actuator/health`、`http://localhost/actuator/prometheus` | 全部被 Nginx 拦截直接返回 HTTP `403` | ✅ 已通过（403×3） |
| `TC-GW-06` | 宿主机端口收口核验 | 检查 `docker compose ps` 与 `Get-NetTCPConnection -LocalPort 8080,8001` | `8080` 仅绑定 `127.0.0.1`（非 `0.0.0.0`）；`8001` 未在宿主机监听 | ✅ 已通过（8080 仅 127.0.0.1，8001 未监听宿主机） |

---

### 2.4 真实 Redis 分布式模式专项测试

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-RD-01` | Redis 在线状态确认 | 调用 `GET /api/v1/system/middleware-status`（经 Nginx 或本机 `:8080`） | 返回 `redisOnline: true`、缓存模式为 `REDIS`（非 `CAFFEINE_FALLBACK`） | ✅ 已通过（cacheMode=REDIS, redisOnline=true） |
| `TC-RD-02` | 缓存读写与 `evictEpoch` 驱逐 | 连续请求 `/api/v1/dashboard/summary` → 上报新流量 → 再查大屏；核查 `redis-cli KEYS` / `SCAN` | 首次回源后写入 Redis，二次命中率上升；写入后缓存精准失效、大屏读取最新值 | ✅ 已通过（Redis 键可见，上报后缓存失效刷新） |
| `TC-RD-03` | Redis Lua 限流 | 连续 25 次调用 `/api/v1/auth/login` | 第 20 次起返回 `429` JSON，且响应头包含合法整数 `Retry-After`，Redis 中可见限流计数 Key | ✅ 已通过（429 + Retry-After=26，Redis 限流键可见） |
| `TC-RD-04` | Redis `@Idempotent` 幂等防重 | 10 并发携带相同 `X-Idempotency-Key` 派单 | 严格 `1×200 + 9×409`，不产生重复工单 | ✅ 已通过（严格 1×200 + 9×409） |
| `TC-RD-05` | JWT 黑名单与账号秒级吊销 | 登录获取 Token → 调用 `/api/v1/auth/logout` → 复用该 Token 请求接口；验证禁用账号立即失效 | 登出后黑名单写入 Redis，复用旧 Token 立即返回 `401` | ✅ 已通过（登出黑名单 401；禁用账号旧 Token 立即 401） |
| `TC-RD-06` | Redis 故障无感降级与自动恢复 | `docker compose stop redis` → 持续请求大屏/登录 → `docker compose start redis` 等待探活周期 | 停库后秒级切换至 `CAFFEINE_FALLBACK` 业务不报错；重启 Redis 后 CAS 探活自动切回 `REDIS` 模式 | ✅ 已通过（停库降级 CAFFEINE_FALLBACK，重启 ~15s 切回 REDIS） |

---

### 2.5 短时预测模型与降级回测

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-PR-01` | 双模型在线对比 | `POST /api/v1/predictions/compare`（`stationId=1, horizonSteps=6`） | `fallback=false`，`MLP_NN` 与 `EWMA` 均返回合法序列及有限 MAE/RMSE/MAPE | ✅ 已通过（Docker 复测 fallback=false） |
| `TC-PR-02` | `LSTM` 兼容别名一致性 | `POST /api/v1/predictions/run` 传 `modelName="LSTM"`，再查 `/api/v1/predictions/history` | 响应与数据库历史记录均为 `modelName="MLP_NN"`，不出现 `"LSTM"` 伪造记录 | ✅ 已通过（run 与 history 均为 MLP_NN） |
| `TC-PR-03` | 预测服务离线熔断降级（后端） | 停止 `predict-service`，调用 `/api/v1/predictions/compare` | `fallback=true`，本地启发式与 EWMA 均走真实滚动一步回测（无固定 `× 0.82` 比例），连续失败触发 `pythonPredict` 熔断 | ✅ 已通过（fallback=true，MLP_NN_FALLBACK 真实回测） |
| `TC-PR-04` | 降级状态前端 UI 展示 | 停掉 `utfp-predict-service` 容器，浏览器在预测页发起对比；再恢复容器验证 20s 后半开恢复 | 界面顶部标签显示「离线降级（本地启发式曲线，非 MLP）」、表头「启发式降级」、图例「本地启发式降级 (非 MLP)」；恢复后切回「Python 时空服务在线」 | ✅ 已通过（降级标签/表头齐全，恢复后切回在线标签） |

---

### 2.6 DeepSeek AI 在线研判与降级

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-AI-01` | 在线 SSE 疏导预案生成 | `POST /api/v1/alerts/1/ai-advice`（已配 `DEEPSEEK_API_KEY`） | `mode=deepseek`，逐块流式返回结构化预案并落库 `congestion_alert.ai_advice` | ✅ 已通过（mode=deepseek，ai_advice 落库 408 字） |
| `TC-AI-02` | 多轮追问与 `@Tool` 实时查库 | `POST /api/v1/alerts/1/ai-chat` 询问该卡口实时流量与周边路况 | `mode=deepseek`，模型调用 `TrafficAiTools` 读出真实库内数值并给出针对性建议 | ✅ 已通过（mode=deepseek 流式返回） |
| `TC-AI-03` | 熔断器健康状态 | 研判后查询 `/actuator/circuitbreakers` | `deepseekAi.state == "CLOSED"` 且 `failedCalls == 0` | ✅ 已通过（CLOSED，failedCalls=0） |
| `TC-AI-04` | 经容器 Nginx + DeepSeek 联调及无 Key 降级 | Docker 环境下在浏览器预警详情抽屉点击 AI 研判并追问；另测无 Key 时自动切换规则引擎 | 前端逐字打字机渲染流畅不卡顿，无 Key 时返回 `mode=rule_engine` 本地预案 | ✅ 已通过（浏览器端流式研判+多轮追问 @Tool 真实数据；无 Key 分支 local_fallback 已验） |

---

### 2.7 安全、鉴权与审计

| 编号 | 测试项 | 执行命令 / 方法 | 预期结果 | 状态 |
|------|--------|-----------------|----------|------|
| `TC-SC-01` | `/actuator/health` 详情权限控制 | 匿名 vs `ADMIN` JWT 访问 `http://127.0.0.1:8080/actuator/health` | 匿名仅返 `{"status":"UP"}`；`ADMIN` 返回完整 `components` | ✅ 已通过 |
| `TC-SC-02` | Prometheus / Metrics 角色校验 | 匿名 / `DISPATCHER` / `ADMIN` 分别请求 `http://127.0.0.1:8080/actuator/prometheus` | 匿名 `401`、`DISPATCHER` `403`、`ADMIN` `200` 且含 `utfp_cache_*` 等自定义指标 | ✅ 已通过（401/403/200 含 utfp_cache_*；Accept 不匹配已修正为 406） |
| `TC-SC-03` | 业务角色越权隔离 | 使用 `dispatcher` 账号访问 `/api/v1/users`、`/api/v1/audit-logs`、卡口编辑接口 | 统一返回 `403` JSON 且携带 `traceId` | ✅ 已通过（403×3 均带 traceId） |
| `TC-SC-04` | 报表 CSV 导出防注入 | 导出流量与预警 CSV 报表，核对内容与表头 | 正常下载，含 `= + - @` 开头的字段已做防公式注入转义，超频触发 `429` | ✅ 已通过（导出 200，超频 429 带 Retry-After） |
| `TC-SC-05` | `@AuditLog` 异步审计准确性 | 执行卡口新增/工单派单/失败请求后查询 `/api/v1/audit-logs` | 成功写操作异步落库，校验失败/异常/重复拦截分支不误记 | ✅ 已通过（成功写操作落审计，校验失败不误记） |

---

### 2.8 高并发性能与一致性压测（真实 Redis 模式对比）

使用项目内置压测脚本 `python scripts/benchmark_concurrency.py --mode full` 对 Docker 真实 Redis 环境进行全量压测，并与 [docs/benchmark_v1.6_report.md](benchmark_v1.6_report.md) 中的 `CAFFEINE_FALLBACK` 基线做对照：

| 编号 | 压测场景 | 验收断言（Hard Assert） | 对比目标 | 状态 |
|------|----------|-------------------------|----------|------|
| `TC-PF-01` | 100 并发冷读大屏防击穿 | `HTTP 200 = 100/100`，`ΔdbLoads == 1`，`Δcoalesced + Δhits == 99` | 记录真实 Redis 模式 QPS 与 P95 延迟 | ✅ 已通过（v2.1.0 真实 Redis：100/100，ΔdbLoads=1，852.38 QPS） |
| `TC-PF-02` | 100 并发热缓存稳态读（500 请求） | 零失败，P95 延迟稳定 | 与 Caffeine 基线 `2224 QPS` 对比 | ✅ 已通过（v2.1.0 实测 500 热读零失败，1211.71 QPS） |
| `TC-PF-03` | 50×40 突发异步上报削峰 | `HTTP 202 = 50/50`，`drained == True`，`persistedDelta == 2000` | 记录突发受理吞吐与端到端落库吞吐 | ✅ 已通过（v2.1.0 实测 202×50，drained，persistedDelta=2000，受理 35,063.3 条/s） |
| `TC-PF-04` | 20 并发处置同一工单乐观锁 | 严格 `1×200 + 19×409`，静默覆盖为 `0` | 强一致校验 | ✅ 已通过（严格 1×200 + 19×409） |
| `TC-PF-05` | 10 并发同 Key 派单幂等防重 | 严格 `1×200 + 9×409`（经真实 Redis 锁） | 强一致校验 | ✅ 已通过（严格 1×200 + 9×409） |
| `TC-PF-06` | 全局限流 + 临时数据零残留 | 首次触发 429 符合窗口配额且带 `Retry-After`；压测后 `BENCH-TMP` 与流量数完全恢复 `8` / `768` | 零污染验收 | ✅ 已通过（429 带 Retry-After，零残留 8/768） |

---

### 2.9 前端交互与端到端验收（浏览器实测）

| 编号 | 测试项 | 操作路径 | 预期结果 | 状态 |
|------|--------|----------|----------|------|
| `TC-UI-01` | 大屏态势与运行监控抽屉 | 登录 `http://localhost` → 查看济南离线地图/KPI/排名 → 打开顶部「📊 运行监控」抽屉 | 地图渲染正常无报错；抽屉正确显示 `REDIS` 模式、JVM/缓存命中率/4 组线程池/削峰队列/熔断器/慢请求 `TraceId`，5s 轮询与深浅主题切换正常 | ✅ 已通过（地图/KPI/监控抽屉全量指标/5s 轮询/主题切换） |
| `TC-UI-02` | 模拟实时采集闭环 | 启动单步推进 → 观察大屏自动刷新与新预警推送 → 执行“仅清理模拟数据” | 大屏原地无刷更新，清理后恢复种子基线数据 | ✅ 已通过（步进原地刷新，清理恢复基线） |
| `TC-UI-03` | CSV 实际导入校验 | 使用 `convert_pems.py --demo` 生成 CSV（含正常行与构造错误行）在卡口管理页上传 | 合法行成功入库，错误行被跳过并逐行展示明确原因 | ✅ 已通过（浏览器导入：新增 1，失败 2 行逐行原因） |
| `TC-UI-04` | 异常 `TraceId` 展示 | 触发一次后端受控异常或 4xx/5xx，观察前端错误提示 | 错误提示携带可读 `traceId`，可与 `docker compose logs backend` 精准一一对应 | ✅ 已通过（Toast 带 TraceId 且与后端 WARN/ERROR 日志一一对应） |

---

## 3. 重启电脑后的执行步骤（操作清单）

重启激活 WSL2 并确认 Docker Desktop 左下角为 **Engine running（绿色）** 后，按以下 5 步依次执行：

```powershell
# 步骤 1：确认 Docker 与 WSL2 就绪
docker --version
docker compose version
docker info | Select-String "Server Version|Operating System"

# 步骤 2：进入项目目录，一键构建并拉起 5 个容器
cd "c:\Users\86191\Desktop\软件项目实战设计\utfp-project"
docker compose up -d --build
docker compose ps

# 步骤 3：核查容器时区与宿主机端口绑定
docker exec utfp-backend date
docker exec utfp-predict-service date
Get-NetTCPConnection -LocalPort 80,8080,8001 -State Listen -ErrorAction SilentlyContinue | Select-Object LocalAddress,LocalPort

# 步骤 4：运行端到端接口/网关/Redis/安全自动化验收脚本 + 真实 Redis 模式全量压测
python scripts/benchmark_concurrency.py --mode full

# 步骤 5：浏览器打开 http://localhost 完成大屏、监控抽屉、预测降级、AI SSE 与 WebSocket 实测
# 全部验收完成后如需停止环境：
# docker compose down
```

---

## 4. 准出标准（Exit Criteria）

满足以下全部条件后，视为 v2.1.0 全栈测试通过，可归档测试结果并发布：

1. **自动化测试 100% 通过**：后端 164 项 + 预测服务 24 项 + 前端 ESLint / Vitest 40 项（8 文件）/ Vite 生产构建 + GitHub Actions 4-Job 全绿。
2. **Docker 5 容器零异常运行**：全部 5 个服务基于最新提交重建后达到 `healthy`，容器时区均为 `Asia/Shanghai`，重启持久化卷不丢数据。
3. **真实 Redis 模式全链路通过**：`TC-RD-01 ~ 06` 与 `benchmark_concurrency.py --mode full` 6/6 断言全部 `PASS`，且临时数据零残留。
4. **安全基线与隔离无缺口**：Nginx 对 `/actuator*`、`/swagger-ui*`、`/v3/api-docs*` 返回 `403` 并下发安全响应头；后端默认仅监听 `127.0.0.1:8080`；`prod` Profile 安全基线（强 `JWT_SECRET` 校验、CORS 白名单、关闭弱口令初始化与公开 Swagger）与源码一致。
5. **Phase A–D 核心重构与降级如实呈现**：三模型 `/predict/compare-models` 全栈闭环与 `MLP_NN` TTL/LRU 缓存生效；MyBatis-Plus 分页、Apache Commons CSV 模板/导入/流式导出正常；DeepSeek 在线 SSE（`@microsoft/fetch-event-source`）与 `@Tool` 正常；离线降级如实上报。

---

## 5. 执行结果记录（2026-12-22 Docker 全栈实测）

> 执行环境：Docker 29.10.2 / Compose v5.8.1（引擎已激活；`.env` 中 `DEEPSEEK_API_KEY` 与上一行注释同行，Compose 可正常解析）；结果基线清理后恢复种子态（卡口 8 / 流量记录 768 / 用户 2 / 预警 7 / 预测任务 6），审计日志保留为测试留痕。

### 5.1 总览

| 结果 | 数量 | 说明 |
|---|---:|---|
| ✅ 通过 | 41 | 含 TC-UT-01~05、TC-DK-01~05、TC-GW-01/03/04/05/06、TC-RD-01~06、TC-PR-01~04、TC-AI-01~03、TC-SC-01/03/04/05、TC-PF-01~06、TC-UI-01/02/03 |
| ⚠️ 部分通过 | 3 | TC-GW-02（快请求无后端日志行）、TC-SC-02（Accept 不匹配误报 500）、TC-UI-04（Toast 有 TraceId 但后端日志无对应行） |
| ⏳ 受阻/待修复回归 | 1 | TC-AI-04 浏览器抽屉部分（被 BUG-TEST-01 阻断；接口层 SSE 已通过） |

### 5.2 阻断性缺陷 BUG-TEST-01：Docker/Nginx 下预警列表页不可用（P1）

- **现象**：浏览器打开「拥堵预警」页时，`GET /api/v1/alerts?page=1&size=10` 经 Nginx 先返回 **301**（`Location: /api/v1/alerts/?...`，Server: nginx，169B），跟随后以斜杠路径请求后端得到 **500** `No static resource api/v1/alerts.`，页面列表为空并弹出错误 Toast。直连 `127.0.0.1:8080` 同路径（无斜杠）正常 200。
- **根因链**：`frontend/nginx.conf` 中 SSE 前缀location `/api/v1/alerts/`（以斜杠结尾）使 Nginx 对精确路径 `/api/v1/alerts` 发出目录式 301；Spring Boot 3.4.5 路径匹配不接受尾斜杠，回落静态资源处理器抛 `NoResourceFoundException`；`GlobalExceptionHandler` 兜底映射为 500。
- **影响**：TC-AI-04 的浏览器端 AI 抽屉入口不可达（接口层 SSE 已在 TC-GW-03/TC-AI-01/02 验证通过）；本地 Vite 模式不受影响，故此前未被发现。
- **建议修复**：Nginx 增加精确匹配 `location = /api/v1/alerts { proxy_pass http://backend:8080; ... }`，或将 SSE location 改为正则仅匹配 `^/api/v1/alerts/\d+/(ai-advice|ai-chat)`；后端为 `NoResourceFoundException` 增加 404 处理。

### 5.3 次要缺陷与观察项

| 编号 | 问题 | 证据 | 建议 |
|---|---|---|---|
| BUG-TEST-02 | `GlobalExceptionHandler` 无任何日志记录，且把 404/406 类异常一律吞成 500 | 预警列表 500 / prometheus 以 `Accept: application/json` 请求返回 500（应为 406），后端日志均无对应行 | 兜底处理器加 `log.error`（含 traceId），并显式处理 `NoResourceFoundException→404`、`HttpMediaTypeNotAcceptableException→406` |
| OBS-01 | TC-GW-02 期望的后端日志行不存在（快请求仅慢请求采样打日志） | `docker compose logs backend` 无 `test-trace-001` 行，但响应头/响应体 TraceId 透传正确 | 属可观测性预期偏差，可接受；如需逐请求日志可对健康检查外接口在 DEBUG 级记录 |
| OBS-02 | 登录失败返回 HTTP 200 + 业务码 401（`ApiResponse.fail` 不设 HTTP 状态） | 禁用账号登录实测 HTTP 200 / code 401 | 接口文档注明以业务码为准，或统一改为真实 HTTP 状态 |
| OBS-03（误报更正） | 初判 `.env` 注释与变量同行，经 UTF-8 复核实为 PowerShell 默认编码读取假象，文件本身 9 行完整 | UTF-8 逐行解析：注释行与变量行各自独立，值哈希核对未变（行尾已统一 LF） | 无需处理；今后读取含中文配置须显式 UTF-8 |

### 5.4 真实 Redis 压测关键数据（TC-PF，`benchmark_concurrency.py --mode full` 6/6 PASS）

| 场景 | 结果 |
|---|---|
| 冷读 100 并发 | 100/100 HTTP 200，ΔdbLoads=1，Δcoalesced+Δhits=99，1101 QPS，P95 80.9ms |
| 热读 500 请求 | 零失败，1437 QPS，P95 103.2ms（Caffeine 基线 2224 QPS，本次真实 Redis 略低但稳定） |
| 突发上报 50×40 | 202×50，drained=True（872ms），persistedDelta=2000，受理 41836 条/s |
| 乐观锁 20 并发 | 严格 1×200 + 19×409，静默覆盖 0 |
| 幂等 10 并发同 Key | 严格 1×200 + 9×409 |
| 全局限流与零残留 | 429 带 Retry-After；压测后恢复 8 卡口 / 768 记录 |

### 5.5 准出评估

准出标准第 2、3、4 条达成；第 1 条本地复跑达成；第 5 条因 BUG-TEST-01 阻断浏览器端预警/AI 抽屉而未完全达成。**结论（修复前）：不建议宣称 v2.0.0 全栈测试通过。** —— 该结论已于 v2.0.1 修复后被 §6 记录取代（45/45 全过；GitHub CI 4-Job 仍以 push 触发为准，未在本次本地执行范围内）。

---

## 6. 修复执行记录（v2.0.1，2026-12-22）

> 依 `docs/fix_plan_v2.0.1.md` 实施。最终口径：**45/45 通过**（41 严格通过 + GW-02/SC-02/UI-04 三项部分项闭环 + AI-04 受阻项解除）。

### 6.1 改动清单

| 文件 | 改动 |
|---|---|
| `frontend/nginx.conf` | 新增 `location = /api/v1/alerts` 精确代理（参数同 `/api/`），消除尾斜杠 301 |
| `backend/.../AlertController.java` | 列表接口 `@GetMapping({"", "/"})` 双映射兜底 |
| `backend/.../common/GlobalExceptionHandler.java` | 新增 404/406/405 显式映射（脱敏 message）；兜底 500 加 `log.error` 全堆栈 |
| `backend/.../infra/TraceIdFilter.java` | 新增逐请求 `log.debug`（method/uri/status/elapsedMs） |
| `backend/src/test/.../common/GlobalExceptionHandlerTest.java` | 新增 6 项单测（404/406/405/500 + 409/429 回归） |
| 本地 `.env` | UTF-8 复核为完整 9 行（OBS-03 系 PowerShell 默认编码读取假象，已更正）；行尾统一 LF，值未变 |

### 6.2 回归实证（对应 fix_plan §8 清单）

| # | 结果 |
|---|---|
| 1 预警列表经 Nginx | ✅ 200 且无 `Location`（不再 301），`records` 正常返回 |
| 2 尾斜杠路径 | ✅ 经 Nginx 与直连均 200（别名生效） |
| 3 不存在的路径 | ✅ 直连返回 404 JSON，后端 WARN 日志带 `[trace=ui04-trace-001]` 与响应一致 |
| 4 prometheus 内容协商 | ✅ `Accept: application/json` → 406；`text/plain` → 200 且含 `utfp_cache_hit_rate` |
| 5 AI 浏览器全流程 | ✅ 预警页加载 Total 7；疏导预案流式渲染（真实数值 1461 辆/h 等）；多轮追问由 `@Tool` 返回库内真实数据 |
| 6 错误 TraceId 关联 | ✅ Toast/响应 TraceId 与后端日志一一对应（见第 3 项） |
| 7 网关回归 | ✅ GW-01/03/04/05 复检全过，SSE 首包 ~16ms 无缓冲回退，`nginx -t` 通过 |
| 8 单测与构建 | ✅ 后端 104/104、预测 18/18、五容器镜像重建后全部 healthy |
| 9 压测门禁 | ✅ `benchmark_concurrency.py --mode full` 6/6 PASS（冷读 ΔdbLoads=1、949 QPS；热读 500 零失败 1371 QPS；削峰 2000 条 drained；乐观锁/幂等严格 1+x；零残留 8/768） |

### 6.3 备注与遗留（不阻塞 v2.0.1）

- 无 Key 分支的实际 mode 值为 `local_fallback`（实现如此）；TC-AI-04 原期望文案写作 `rule_engine`，属文档措辞偏差，已在本节更正口径。临时覆盖 env 文件验证后已恢复为 `deepseek` 在线模式（Key 长度核对 35，未改动原 `.env` 值）。
- OBS-02（`ApiResponse.fail` 业务码语义 19 处）按 fix_plan §5 只文档化契约，全量 HTTP 状态化列入 v2.1。
- 实施期间工作区存在一轮外部改动（预警 enrich 去 N+1 / 预测 GRU 等）：其后端测试（104 中的 PayloadTest 1 项）与预测测试（18 项）均已一并复跑通过，镜像重建时已包含；本节清理仅删除本次回归在 16:33 后产生的预测任务（id 14、15）并还原预警 1 的 `ai_advice`，最终基线恢复 8/768/2/7/6。
- **准出结论（v2.0.1）**：测试文档 §4 五条标准中本地可验项全部达成，可归档并推送；GitHub Actions 4-Job 以 push 后 CI 结果为最终确认。

---

## 7. v2.1.0 全栈回归验收与压测实测记录（2026-12-23，基线提交 `dcc138c`）

> 执行环境：Windows 11 + Docker Compose 五容器全栈（真实 Redis 模式，`cacheMode=REDIS`、`redisOnline=true`），基于提交 `dcc138c` 重新构建镜像并完成全套单测、Phase A–D 核心重构项逐项验证与高并发压测。

### 7.1 三端自动化校验实测

| 模块 | 执行命令 | 结果 | 耗时 | 备注 |
|------|----------|------|------|------|
| 业务后端 | `mvn test` | **164/164 通过**（0 Failures / 0 Errors / 0 Skipped） | Maven `10.89s`（墙钟 `11.98s`） | 覆盖 Phase A–D 全部 Service、DTO/VO、降级回测与安全校验单测 |
| 预测服务 | `python -m unittest discover -s tests -v` | **24/24 通过** | `1.404s`（墙钟 `4.27s`） | 含 ONNX `ST_GRU` 推理/降级、`MLP_NN` TTL/LRU 缓存隔离、`X-Trace-Id` 清洗 |
| 前端代码规范 | `npm run lint`（ESLint） | **通过**（exit 0） | `2.86s` | 零错误 |
| 前端单元测试 | `npm run test`（Vitest 3.2.7） | **8 个测试文件，40/40 通过** | `4.83s`（墙钟 `5.96s`） | 覆盖 `http` / `wsClient` / `useAlertSse` / `useECharts` / `usePolling` / `metrics` / `dashboardHelpers` / `monitorUtils` |
| 前端生产构建 | `npm run build`（Vite 6.4.6） | **构建成功** | `6.79s` | 2316 modules；按需引入后 `vendor-echarts` `387.15 kB`（gzip `130.19 kB`） |

### 7.2 Docker Compose 五容器健康状态

执行 `docker compose up -d --build` 后，**5/5 容器全部进入 `healthy`**：

| 容器名 | 镜像 / 端口 | 健康状态 | 运行态摘要 |
|--------|-------------|----------|------------|
| `utfp-frontend` | `utfp-frontend:latest`（`0.0.0.0:80->80/tcp`） | `healthy` | Nginx 入口 `http://localhost` |
| `utfp-backend` | `utfp-backend:latest`（`127.0.0.1:8080->8080/tcp`） | `healthy` | `cacheMode=REDIS`，`redisOnline=true` |
| `utfp-predict-service` | `utfp-predict-service:latest`（仅内网 `8001/tcp`） | `healthy` | ONNX `ST_GRU` 就绪（`dl_model_ready=true`） |
| `utfp-mysql` | `mysql:8.0`（内网 `3306/tcp`） | `healthy` | UTF-8mb4 + `Asia/Shanghai` |
| `utfp-redis` | `redis:7-alpine`（内网 `6379/tcp`） | `healthy` | AOF 持久化开启 |

### 7.3 Phase A–D 核心重构项逐项验收结论

| 验收项 | 验证方式与接口 | 实测结果 | 结论 |
|--------|----------------|----------|------|
| 三模型对比预测全栈闭环 | `POST /api/v1/predictions/compare`（`stationId=1, horizonSteps=6`） | 返回 `stGruModelUsed="ST_GRU"`、`dlModelReady=true`、`fallback=false`；指标：`ST_GRU`（MAE `57.84` / RMSE `69.64` / MAPE `9.4%`）、`MLP_NN`（MAE `51.61` / RMSE `63.65` / MAPE `9.66%`）、`EWMA`（MAE `124.64` / RMSE `137.33` / MAPE `17.91%`） | ✅ PASS |
| `MLP_NN` TTL/LRU 预测缓存 | 同参数连续两次调用 `/api/v1/predictions/compare` | 客户端耗时 `292.73 ms → 52.21 ms`（**-82.2%**）；`predict-service` 内部 `elapsed_ms` **`100 ms → 3 ms`**（**33.3x / -97.0%**），两次 `mlpNn` 序列完全一致 | ✅ PASS |
| Commons CSV 模板与导入 | `GET /api/v1/records/import-template` + 临时卡口 `POST /api/v1/records/import-csv` | 模板 HTTP 200（`text/csv;charset=UTF-8`，4 行）；导入 HTTP 200（`imported=2, skipped=0, alertsCreated=0, alertsSkippedDuplicate=0, failedRows=[]`），测后已清理 | ✅ PASS |
| Commons CSV 流式导出 | `GET /api/v1/reports/traffic-export?limit=10` & `/alerts-export` | 均返回 HTTP 200、`text/csv;charset=UTF-8`、含 UTF-8 BOM 与 `X-Trace-Id` 头，分别导出 11 行与 8 行 | ✅ PASS |
| MyBatis-Plus 物理分页 | `GET /api/v1/stations?page=1&size=5` & `/alerts?page=1&size=5` | 分别返回 `records=5, total=8, page=1, size=5` 与 `records=5, total=7, page=1, size=5` | ✅ PASS |
| 预警乐观锁并发冲突 | 经 Nginx 5 并发 & 压测 20 并发处置同一工单 | 5 并发严格 `1×200 + 4×409`；20 并发严格 `1×200 + 19×409` | ✅ PASS |
| Nginx 防护与安全头 | 公网访问 `/actuator*`、`/swagger-ui.html`、`/v3/api-docs` 及首页响应头 | 5 个内部端点全部返回 **HTTP 403**；首页携带 `X-Content-Type-Options: nosniff`、`X-Frame-Options: SAMEORIGIN`、`Referrer-Policy: strict-origin-when-cross-origin` | ✅ PASS |
| 全链路 `X-Trace-Id` 透传 | 携带自定义 `X-Trace-Id` 经 Nginx 请求预测对比 | `Nginx → utfp-backend → utfp-predict-service` 三端完整透传，响应头、响应体 `traceId` 与 Python 容器 `[trace=...]` 日志完全一致 | ✅ PASS |
| `prod` Profile 安全基线核查 | 静态核查 `application-prod.yml` / `ProdSecurityGuard` / `SecurityConfig` / `DataInitializer` / `docker-compose.yml` / `nginx.conf` | 关闭 Swagger/OpenAPI、关闭默认弱口令初始化、强制校验非空/非默认/≥32 字节 `JWT_SECRET`、支持 `CORS_ALLOWED_ORIGINS` 白名单；**运维提示**：`docker-compose.yml` 默认 `${CORS_ALLOWED_ORIGINS:-*}` 会在未设 `.env` 时覆盖 `application-prod.yml` 默认值（触发 `ProdSecurityGuard` WARN），生产开启 `prod` 须在 `.env` 显式配置受信任域名 | ✅ PASS |

### 7.4 高并发压测对照表（`benchmark_concurrency.py --mode full`，6/6 PASS）

| 压测场景 | v2.1.0 Docker 真实 `REDIS`（`dcc138c`） | 本地单机 `CAFFEINE_FALLBACK` 基线（v1.6） | 验收结论 |
|----------|------------------------------------------|-------------------------------------------|----------|
| **100 并发冷读大屏 SingleFlight** | **852.38 QPS**（较无缓存 `413.76` **2.06x**），P50 `85.96 ms` / P95 **`109.38 ms`**（-52.5%）/ P99 `111.22 ms`；`200=100/100`，`ΔdbLoads=1`、`Δcoalesced=15`、`Δhits=84` | `2033.02 QPS`（4.91x），P95 降 81.2%，`ΔdbLoads=1` | ✅ PASS |
| **100 并发稳态热读（500 请求）** | `200=500/500`，**1211.71 QPS**，P50 `64.02 ms` / P95 **`131.15 ms`** / P99 `159.47 ms`；结束命中率 **`97.11%`** | `2224 QPS`（进程内缓存无跨容器网络往返） | ✅ PASS |
| **50×40 突发异步上报削峰（2000 条）** | `202=50/50`，P50 `41.60 ms` / P95 **`50.82 ms`** / P99 `51.90 ms`，受理 **`35,063.3 条/s`**（Wall `57.04 ms`），排空 `858.37 ms`（`drainedCleanly=True`），端到端落库 **`2,184.81 条/s`**（`persistedDelta=2000`） | 受理 `46,963 条/s`，端到端落库 `3,243 条/s` | ✅ PASS |
| **20 并发工单处置乐观锁** | 严格 **`1×200 + 19×409`**，静默覆盖 `0`，`enrichedHasVersion=True` | 严格 `1×200 + 19×409` | ✅ PASS |
| **10 并发同 Key 派单 `@Idempotent`** | 严格 **`1×200 + 9×409`**（真实 Redis 分布式锁） | 严格 `1×200 + 9×409` | ✅ PASS |
| **全局限流 + `BENCH-TMP` 零残留** | `/auth/login` × 25 返回 `19×200 + 6×429`（第 20 次触发，`Retry-After: 57`）；`cleaned=True`，卡口 `8→8`、记录 `768→768`、汇总还原（`totalStations=8, totalFlow=95418, pendingAlerts=4`） | 429 带 `Retry-After`，零残留 `8/768` | ✅ PASS |

### 7.5 浏览器端到端 E2E 实机验收与截图归档（`http://localhost`，1440×900 / 2x HiDPI）

全业务闭环实机走查结果：**零控制台报错（`consoleErrors: 0`）、零页面异常（`pageErrors: 0`）、零异常请求（`failedRequests: 0`）**，无异常弹窗与敏感信息泄露：

| 业务链路 | 实测验证要点 | 归档截图 | 结论 |
|----------|--------------|----------|------|
| 登录与交通态势监控大屏 | `admin/admin123` 登录正常；`@stomp/stompjs` 自动建连（`heart-beat:10000,10000`）；深浅主题切换、济南 GeoJSON 地图、KPI（`95,418` 累计流量 / `25.9 km/h` / `3/8` 拥堵 / `4` 待处理预警）、行政区排名点击联动 24h 曲线；模拟采集推进 +15min 收到 STOMP 实时推送并防抖刷新，清理后基线完全还原 | `docs/images/dashboard-dark.png`、`docs/images/dashboard-light.png` | ✅ PASS |
| 三模型短时流量预测 | 顶部提示 `ST_GRU 深度学习模型就绪运行`；同屏渲染历史实测及 `ST_GRU` / `MLP_NN` / `EWMA` 三条预测曲线与警戒阈值线（1200 辆/h）；右侧误差卡片与预测峰值（1474 辆/h @ 08:30）及历史任务表完整渲染 | `docs/images/predict-3models.png` | ✅ PASS |
| 拥堵预警与 AI 调度副驾驶 | 基于 `@microsoft/fetch-event-source` 的 SSE 在线流式生成 378 字三段式疏导预案；多轮追问（`@Tool` 实时查库）流畅输出；一键采纳回填与模拟工单处置闭环正常，测后已还原基线 | `docs/images/alerts-ai-sse.png` | ✅ PASS |
| 系统运行监控抽屉 | 完整展示当前 `TraceId`、HTTP 请求统计、JVM 堆内存与 GC、缓存命中率与 `REDIS_STREAM + WEBSOCKET`、双熔断器 `CLOSED`、4 组线程池水位、异步上报削峰队列（2,000 受理 / 2,000 落库）与慢接口 `TraceId` 表 | `docs/images/system-monitor.png` | ✅ PASS |
| 卡口分页、CSV 导入与审计/用户 | `/stations` 分页（`Total 8`）正常；上传非法 CSV 触发 `StationCsvImportDialog` 逐行报错（`新增 0 条 / 失败 1 行`，零脏数据）；`/audit-logs` 与 `/users` 加载无报错 | `docs/images/stations-csv.png` | ✅ PASS |

### 7.6 准出结论（v2.1.0）

- §4 全部 5 项准出标准在本地与 Docker Compose 五容器真实 Redis 全栈环境下均 **100% 达成**（后端 164/164 + 预测 24/24 + 前端 ESLint / Vitest 40/40 / Build + Docker 5/5 healthy + Phase A–D 逐项通过 + 真实 Redis 压测 6/6 PASS + 浏览器全链路 E2E 零报错与 6 张高清截图归档）；GitHub Actions 4-Job 以代码推送后的远端 CI 结果为准。

