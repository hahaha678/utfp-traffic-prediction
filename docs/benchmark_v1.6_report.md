# UTFP 第一期高并发核心优化与压测量化对比报告 (v1.6)

- **生成时间**: `2026-12-21 23:42:47`
- **目标服务**: `http://127.0.0.1:8080`
- **测试环境**: `Microsoft Windows 11 (10.0.22631)` / `AMD Ryzen 7 8845H (8C/16T)` / `27.8 GB RAM`（本地单机同机压测）
- **缓存模式**: `CAFFEINE_FALLBACK` (`redisOnline=False`)
- **基线数据时间**: `2026-12-21 23:22:06`

## 1. 自动化验收断言总览 (6/6 通过)

| 验收项 | 状态 | 实测详情 |
| :--- | :---: | :--- |
| R12 SingleFlight 击穿合并 (100并发) | **PASS** | 200=100/100, ΔdbLoads=1, Δcoalesced=26, Δhits=73 (期望 ΔdbLoads==1 且 Δcoalesced+Δhits==99) |
| R6/R14/R16 异步削峰上报 (50x40=2000条) | **PASS** | HTTP202=50/50, P95=39.57ms, drained=True, persistedDelta=2000 |
| R3 工单乐观锁防并发覆盖 (20并发) | **PASS** | HTTP={'409': 19, '200': 1}, enrichedHasVersion=True (期望严格 1x200 + 19x409) |
| R5 @Idempotent 幂等防重 (10并发同Key) | **PASS** | HTTP={'409': 9, '200': 1} (期望严格 1x200 + 9x409) |
| R8/R10/R15 全局限流 429 + Retry-After + JSON | **PASS** | HTTP={'200': 19, '429': 6}, first429=20, Retry-After=['58', '58', '58', '58', '58'], Content-Type=['application/json', 'application/json', 'application/json', 'application/json', 'application/json'] |
| R10/R16 临时卡口 BENCH-TMP 零残留清理 | **PASS** | cleaned=True, stations 8->8, records 768->768, summary={'totalStations': 8, 'totalFlow': 95418, 'pendingAlerts': 3} |

## 2. 场景 1：大屏高并发读与 SingleFlight 击穿合并 (`/api/v1/dashboard/summary`)

### 2.1 缓存驱逐后 100 并发冷读（防缓存击穿）

| 指标 | 优化前 (Baseline) | 优化后 (v1.6) | 改善幅度 |
| :--- | :---: | :---: | :---: |
| 吞吐量 (QPS) | 413.76 | 2033.02 | +391.4% (4.91x) |
| P50 耗时 (ms) | 191.69 | 33.34 | -82.6% |
| P95 耗时 (ms) | 230.31 | 43.3 | -81.2% |
| P99 耗时 (ms) | 234.3 | 44.82 | -80.9% |
| 总耗时 Wall (ms) | 241.68 | 49.19 | -79.6% |
| SingleFlight 合并指标 | N/A (无保护，100次并发回源) | `ΔdbLoads=1`, `Δcoalesced=26`, `Δhits=73` | 回源次数 100 -> 1 |

### 2.2 热缓存 100 并发稳态读（500 请求）

| 指标 | 优化前 (Baseline) | 优化后 (v1.6) | 改善幅度 |
| :--- | :---: | :---: | :---: |
| 吞吐量 (QPS) | 1790.56 | 2224.02 | +24.2% (1.24x) |
| P50 耗时 (ms) | 41.06 | 35.45 | -13.7% |
| P95 耗时 (ms) | 97.24 | 68.94 | -29.1% |
| P99 耗时 (ms) | 125.06 | 89.24 | -28.6% |

## 3. 场景 2：高并发异步上报削峰 (`/api/v1/ingest/traffic`)

| 指标 | 实测值 |
| :--- | :--- |
| 并发规模 | 50 并发 × 40 条/批 = **2000 条** |
| HTTP 202 受理结果 | `{'202': 50}` (202 成功: 50/50) |
| 202 接口受理延迟 | P50 `34.37 ms` / P95 `39.57 ms` / P99 `40.15 ms` |
| 突发受理吞吐（50×40 条） | `46963.35 records/s` (Wall `42.59 ms`，短时突发受理速率，非长稳持续吞吐) |
| 后台队列排空耗时 | `574.07 ms` (`drainedCleanly=True`) |
| 端到端落库吞吐 | `3243.3 records/s` (`persistedDelta=2000`) |

## 4. 场景 3：工单乐观锁并发防覆盖 & `@Idempotent` 幂等防重

| 测试项 | 优化前 (Baseline) | 优化后 (v1.6) |
| :--- | :--- | :--- |
| 20 并发处置同一工单 (`PUT /alerts/{id}/handle`) | HTTP `{'200': 20}` (静默覆盖 `19` 次) | HTTP `{'409': 19, '200': 1}` (静默覆盖 `0` 次) |
| 10 并发同 `X-Idempotency-Key` 派单 (`POST /alerts/dispatch`) | N/A | HTTP `{'409': 9, '200': 1}` (仅 1 次成功) |

## 5. 场景 4：全局 `@RateLimit` 限流与 `Retry-After` 响应头验证

| 指标 | 实测值 |
| :--- | :--- |
| 探测接口 | `/api/v1/auth/login` (连续 25 次请求) |
| HTTP 状态码分布 | `{'200': 19, '429': 6}` |
| 首次触发 429 | 第 `20` 次请求 |
| `Retry-After` 响应头样本 | `['58', '58', '58', '58', '58']` (`hasValidRetryAfter=True`) |
| 429 `Content-Type` | `['application/json', 'application/json', 'application/json', 'application/json', 'application/json']` |

## 6. 数据清理与中间件水位验证

- 临时卡口 `BENCH-TMP` 清理状态: `cleaned=True`
- 压测前后启用卡口总数: `8` -> `8`
- 压测前后流量记录总数: `768` -> `768`
- 压测前后大屏基线汇总: `before={"totalStations": 8, "totalFlow": 95418, "pendingAlerts": 3}` -> `after={"totalStations": 8, "totalFlow": 95418, "pendingAlerts": 3}`
- 结束时线程池水位 (`threadPools`): `{"aiSseExecutor": {"active": 0, "activeCount": 0, "poolSize": 0, "corePoolSize": 4, "maxPoolSize": 12, "queueSize": 0, "queueCapacity": 32, "completedTaskCount": 0}, "ingestConsumerExecutor": {"active": 0, "activeCount": 0, "poolSize": 1, "corePoolSize": 1, "maxPoolSize": 1, "queueSize": 0, "queueCapacity": 64, "completedTaskCount": 1}, "asyncAuditExecutor": {"active": 0, "activeCount": 0, "poolSize": 2, "corePoolSize": 2, "maxPoolSize": 4, "queueSize": 0, "queueCapacity": 200, "completedTaskCount": 7}, "alertEventExecutor": {"active": 0, "activeCount": 0, "poolSize": 2, "corePoolSize": 2, "maxPoolSize": 4, "queueSize": 0, "queueCapacity": 128, "completedTaskCount": 3}}`
- 结束时缓存统计 (`cacheMetrics`): `{"hits": 594, "misses": 29, "dbLoads": 3, "hitRate": 95.35, "singleFlightCoalesced": 26}`
