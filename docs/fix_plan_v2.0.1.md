# UTFP v2.0.1 修复方案

> **来源**：`docs/test_plan.md` §5 执行记录（2026-12-22 Docker 全栈实测）
> **状态**：已按本方案实施并回归通过（2026-12-22，详见 `docs/test_plan.md` §6）。
> **修复目标**：关闭阻断性缺陷 BUG-TEST-01、BUG-TEST-02，处理观察项 OBS-01~03，
> 并完成 TC-AI-04 / TC-UI-04 / TC-GW-02 / TC-SC-02 的回归后归档 v2.0.1。

---

## 1. 修复总览

| 编号 | 优先级 | 问题 | 主要改动文件 | 验收用例 |
|---|---|---|---|---|
| BUG-TEST-01 | 🔴 P1 阻断 | Nginx 对 `GET /api/v1/alerts` 发 301 → 后端 500，预警列表页不可用 | `frontend/nginx.conf`（必改）；`AlertController.java`（建议） | TC-GW-02、TC-AI-04、TC-UI-01（预警入口） |
| BUG-TEST-02 | 🟠 P2 | 全局异常处理器无日志，且把 404/406 类异常吞成 500 | `backend/.../common/GlobalExceptionHandler.java` + 新增单测 | TC-UI-04、TC-SC-02、TC-GW-02 |
| OBS-01 | 🟡 P3 | 快请求无后端日志行，TraceId 仅在响应头/体可见 | `TraceIdFilter.java`（加 DEBUG）+ 测试期望修订 | TC-GW-02 |
| OBS-02 | 🟡 P3 | `ApiResponse.fail` 返回 HTTP 200 + 业务码（如登录失败 401）仅在响应体 | 本版本：文档注明契约；全量改造列入 v2.1 | TC-RD-05（回归） |
| OBS-03 | 🟢 P4 | `.env` 第 1、7 行注释与下一行变量同物理行 | 本地 `.env`（gitignored，不入仓） | TC-AI-01（重建后端后复核） |

**原则**：最小改动、不改变现有响应体格式（`code/message/data/timestamp/traceId`，前端 `http.js` 拦截器依赖此格式）、无数据库结构变更、无接口语义变更。保留当前工作区既有未提交改动（两 Dockerfile 的 `tzdata`、README 措辞），修复时只触碰下表文件。

> **实施前提（2026-12-22 补充）**：测试执行期间工作区出现一轮外部改动（预警 `enrichAlerts` 去 N+1、预测载荷与 GRU 模型等，含 `AlertController.java`、`PredictionController.java`、`predict-service/` 多文件）。已核实预警列表的 `@GetMapping` 映射未变（§2.3 假设仍成立），但实施修复**必须以当前工作区代码为准重新核对**，且运行中容器为旧镜像、需随修复一并 `--build` 重建后才包含这些改动。

---

## 2. BUG-TEST-01 详细方案：Nginx 预警列表 301→500

### 2.1 根因链（已实证）

```
浏览器 GET /api/v1/alerts?page=1&size=10
  → Nginx 301 Location: /api/v1/alerts/?page=1&size=10   （SSE 前缀 location /api/v1/alerts/ 以斜杠结尾）
  → Spring Boot 路径不接受尾斜杠 → NoResourceFoundException
  → GlobalExceptionHandler 兜底 → HTTP 500 "No static resource api/v1/alerts."
```

证据：Nginx access log 中 `301 169` 紧跟 `500 180`；直连 `127.0.0.1:8080/api/v1/alerts`（无斜杠）返回 200。

### 2.2 主修复（必改）：`frontend/nginx.conf` 增加精确匹配 location

在 `/actuator` 精确匹配之后、SSE 前缀 location 之前增加（参数与常规 `/api/` 一致）：

```nginx
# 预警列表精确路径：避免被下方以斜杠结尾的 SSE 前缀 location
# 301 重定向到尾斜杠版本（Spring Boot 不接受尾斜杠会 500）
location = /api/v1/alerts {
    proxy_pass http://backend:8080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Trace-Id $http_x_trace_id;
    proxy_connect_timeout 10s;
    proxy_read_timeout 120s;
    proxy_send_timeout 120s;
}
```

- 精确匹配 `=` 优先级最高，不影响 `/api/v1/alerts/{id}/...` 仍走 SSE location（流式关闭缓冲、3600s 超时不变）。
- 备选方案（不采用）：把 SSE location 改正则 `~ ^/api/v1/alerts/\d+/(ai-advice|ai-chat)$`。可达目的，但会使 `handle/dispatch/ai-chat/history` 的超时/缓冲行为变化，改动面更大。

### 2.3 纵深防御（建议）：后端列表接口同时接受尾斜杠

`AlertController.list` 现为裸 `@GetMapping`（类级 `/api/v1/alerts`）。改为同时映射空与斜杠：

```java
@GetMapping({"", "/"})
```

这样任何客户端直连8380 发送 `/api/v1/alerts/`（含经其他代理）也得到 200 而非 404/500，与 Nginx 修复互为兜底。无接口语义变化。

### 2.4 验收

1. 经 Nginx `GET /api/v1/alerts?page=1&size=10` 返回 **200 且不发生 301**（curl 不跟随重定向核对状态码与 `Location` 头缺失）。
2. 经 Nginx `GET /api/v1/alerts/?page=1&size=10` 返回 200（依赖 2.3）或至少不再 500。
3. 浏览器预警页列表正常加载，AI 抽屉可打开，`ai-advice` / `ai-chat` 流式逐字渲染（TC-AI-04 浏览器部分）。
4. 容器内 `nginx -t` 通过；SSE 子路径首包时延与此前一致（无缓冲回退）。

---

## 3. BUG-TEST-02 详细方案：异常处理器补日志与状态映射

### 3.1 改动：`GlobalExceptionHandler.java`

1. 新增 `Logger`，兜底处理器改为记录完整异常栈（含 MDC traceId，日志格式已含 `[trace=...]`）：
   ```java
   @ExceptionHandler(Exception.class)
   @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
   public ApiResponse<Void> handleGeneric(Exception ex) {
       log.error("系统内部异常: method/uri 见 traceId 上下文", ex);
       return ApiResponse.fail(500, "系统内部异常: " + ex.getMessage());
   }
   ```
   （message 保持现状以免影响前端展示与既有测试；可后续再做脱敏。）
2. 新增显式映射（响应体格式不变）：
   | 异常 | HTTP | 业务码 | 响应 message |
   |---|---|---|---|
   | `NoResourceFoundException`（`org.springframework.web.servlet.resource`） | 404 | 404 | `请求的资源不存在` |
   | `HttpMediaTypeNotAcceptableException` | 406 | 406 | `不支持的请求协商类型` |
   | `HttpRequestMethodNotSupportedException`（可选） | 405 | 405 | `请求方法不被允许` |
3. 404/406 分支加 `log.warn`（便于 TC-UI-04 的 Toast→日志关联）；409/429/400/403 既有分支行为不变。

### 3.2 新增单测：`backend/src/test/.../common/GlobalExceptionHandlerTest.java`

- 404 映射：`handleNoResource` 的 `@ResponseStatus` 与 body code=404。
- 406 映射：同理 code=406。
- 兜底：普通 `RuntimeException` 仍为 500 且不抛异常。
- 回归：409/429 返回 `ResponseEntity` 状态未变（与既有控制器测试互补）。
- 预计新增约 5 项，后端总数 97 → 102。

### 3.3 验收

1. `cd backend && mvn -B test` 全绿（102 项）。
2. 直连（不经 Nginx）请求不存在路径 → HTTP **404** JSON（含 traceId）；后端日志出现对应 `[trace=...]` WARN 行。
3. `Accept: application/json` 请求 `/actuator/prometheus`（ADMIN）→ HTTP **406** JSON（不再 500）；`Accept: text/plain` 仍 200 且含 `utfp_cache_*`（TC-SC-02 完整通过）。

---

## 4. OBS-01：TraceId 日志可见性（决策项）

现状：`TraceIdFilter` 仅慢请求（≥500ms）打 WARN，正常快请求无日志行，TC-GW-02 期望的“后端日志带 `[trace=test-trace-001]`”在健康检查场景不成立（透传本身正确）。

**推荐**：`TraceIdFilter` 在 `finally` 中增加一条 `log.debug("request method={} uri={} status={} elapsedMs={}", ...)`，并修订测试文档期望为“错误/慢请求以 WARN/ERROR 与 traceId 关联，正常请求以响应头/体透传为准（DEBUG 级别可查逐请求日志）”。不引入 INFO 逐请求访问日志（流量与噪声成本不划算）。BUG-TEST-02 的异常日志落地后，TC-UI-04 的错误场景关联即完备。

---

## 5. OBS-02：业务码与 HTTP 状态不一致（本版本只文档化）

- 现状：`ApiResponse.fail(...)` 共 19 处（Alert 3 / Auth 1 / Prediction 4 / Station 2 / User 3 等控制器直返），均为 HTTP 200 + 响应体业务码；异常处理器路径（400/403/409/429）才设真实 HTTP 状态。
- 为何不顺手改登录 401：前端 `http.js` 错误拦截器对真实 HTTP 401 会清 token 并强制跳转 `/login`，若只改后端登录接口为真实 401，将破坏登录页错误提示（循环跳转/无提示），必须前后端协同（拦截器对 `/auth/login` 豁免跳转并展示 body.message）。
- **本版本处理**：在 README 接口说明与测试文档中注明契约“直返失败以业务码为准，异常路径以 HTTP 状态为准”；全量改造（19 处直返统一 `ResponseEntity` + 前端拦截器适配）列入 v2.1 技术债，不阻塞本次发布。

---

## 6. OBS-03：`.env` 换行修复（本地运维项，不入仓）

1. 备份：`Copy-Item .env .env.bak`（已被 gitignore 覆盖范围外文件名注意清理）。
2. 在第 1、7 行注释文本末尾插入换行，使 `MYSQL_HOST=...`、`DEEPSEEK_API_KEY=...` 各自独立成行；值部分逐字不改。
3. 验证：`docker compose config` 中两变量长度与修复前一致（不打印值）；`docker compose up -d --force-recreate backend` 后 `GET /api/v1/system/middleware-status` 仍 `aiConfigured=true`。

---

## 7. 实施步骤

```powershell
# 0) 前置：确认工作区仅含预期改动，本次不触碰 Dockerfile/README 既有 diff
git status --short

# 1) 改 frontend/nginx.conf（§2.2) + AlertController @GetMapping({"","/"})（§2.3）
# 2) 改 GlobalExceptionHandler（§3.1) + 新增 GlobalExceptionHandlerTest（§3.2)
#    可选：TraceIdFilter DEBUG 日志（§4)
# 3) 本地单测
cd backend; mvn -B test          # 期望 102 项全绿
cd ..\predict-service; python -m unittest discover -s tests -v   # 未改动，12 项回归

# 4) 重建受影响镜像并重启（前端为纯静态配置变更，构建走缓存）
docker compose up -d --build backend frontend
docker compose ps                # 五容器 healthy

# 5) 接口层回归（见 §8 清单第 1~4 项）
# 6) 浏览器回归：预警列表加载 + AI 抽屉流式 + 追问（TC-AI-04）
# 7) 可选：无 Key 规则引擎分支验证（见 §8 注）
# 8) 全量压测作最终门禁（直接打 8080，后端回归后执行）
python scripts/benchmark_concurrency.py --mode full   # 期望 6/6 PASS

# 9) 文档回写：
#    - docs/test_plan.md：TC-GW-02 / TC-SC-02 / TC-AI-04 / TC-UI-04 状态翻转为通过，§5 追加修复记录；
#      TC-UT-01 计数 97 → 102（若新增单测）
#    - README.md：全仓检索 "97" 的测试数量表述同步更新
```

> 无 Key 分支验证（§8 注）：Key 存于本地 `.env`，可安全临时覆盖——
> `$env:DEEPSEEK_API_KEY=''` 后 `docker compose up -d --force-recreate backend`，经 Nginx SSE 验证返回 `mode=rule_engine`；
> 随后 `Remove-Item Env:DEEPSEEK_API_KEY` 并再次 `--force-recreate backend`，验证 `aiConfigured=true` 且恢复 `mode=deepseek`。操作前后核对 `.env` 文件未被修改。

---

## 8. 回归验证清单

| # | 验证项 | 方法 | 期望 | 对应 TC |
|---|---|---|---|---|
| 1 | 预警列表经 Nginx | `GET http://localhost/api/v1/alerts?page=1&size=10`（不跟随重定向） | 200，无 301 | TC-GW-02 / TC-AI-04 前置 |
| 2 | 尾斜杠路径 | `GET /api/v1/alerts/?...`（直连 + 经 Nginx） | 200（别名生效） | BUG-TEST-01 纵深 |
| 3 | 不存在的路径 | 直连 `GET /api/v1/nope` | 404 JSON + 后端 WARN 日志带 traceId | TC-UI-04 |
| 4 | prometheus 内容协商 | ADMIN + `Accept: application/json` / `text/plain` | 406 / 200 含 `utfp_cache_*` | TC-SC-02 |
| 5 | AI 浏览器全流程 | 预警页打开工单 → AI 研判逐字流式 → 多轮追问 | 渲染流畅，走 `@Tool` 返回真实数据 | TC-AI-04 |
| 6 | 错误 TraceId 关联 | 触发一次 404/500，看 Toast 与 `docker compose logs backend` | traceId 一一对应 | TC-UI-04 |
| 7 | 网关回归 | GW-01/03/05/06 快速复检（SPA/SSE/403/端口） | 与修复前一致 | TC-GW-01/03/05/06 |
| 8 | 单测与构建 | 后端 `mvn -B test`、前端镜像构建 | 102 项全绿、镜像构建成功 | TC-UT-01/03 |
| 9 | 压测门禁（可选但推荐） | `benchmark_concurrency.py --mode full` | 6/6 PASS，零残留 8/768 | TC-PF-01~06 |

---

## 9. 风险与回滚

| 风险 | 缓解 |
|---|---|
| Nginx 精确 location 写错导致列表仍走错代理 | 改后先 `nginx -t`，再用第 8 项第 1 条 curl（不跟随重定向）核对，再开浏览器 |
| `@GetMapping({"", "/"})` 与既有默认映射冲突 | Spring 允许同方法多路径；单测/启动日志可验证无 “Ambiguous mapping” 报错 |
| 异常 message 改动影响前端断言 | 仅新增 404/406 分支的 message；既有 400/403/409/429/500 的 message 与格式不变，前端拦截器按 `code` 分支不受影响 |
| 新增单测使总数变化导致文档数字过期 | §7 第 9 步同步更新 README 与 test_plan 中的 “97” 表述 |
| 误伤工作区既有未提交改动 | 修复仅限 §1 表内文件；提交前逐文件 `git diff` 确认 |

**回滚**：还原 `frontend/nginx.conf`、`AlertController.java`、`GlobalExceptionHandler.java`（及删除新增测试类）后 `docker compose up -d --build backend frontend` 即可；无数据库结构与数据变更需要回滚；`.env` 以 `.env.bak` 还原。

---

## 10. 工作量与准出

- 工作量估计：代码改动约 0.5h，本地单测 + 镜像重建 + 接口/浏览器回归约 1h，全量压测约 5min。
- 准出：§8 清单 1~8 全过（9 推荐执行）后，BUG-TEST-01/02 关闭；`test_plan.md` 第 4 章准出标准第 5 条达成；§5.1 受阻/部分项清零，方可宣称 v2.0.1 全栈测试通过并推送。
- 明确不做（另列 v2.1）：`ApiResponse.fail` 全量 HTTP 状态化、逐请求 INFO 访问日志、无 Key 分支的自动化用例沉淀。
