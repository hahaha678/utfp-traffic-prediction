# 模拟实时采集引擎（Traffic Stream Simulator）

为便于演示"实时路况演进 → 自动触发预警 → 大屏无感联动刷新"的完整链路，系统内置了一个可开关的模拟实时采集引擎。Swagger 分组为 `10. 模拟实时采集引擎`。

## 工作原理

```mermaid
sequenceDiagram
    participant UI as 前端大屏
    participant API as SimulatorController
    participant SIM as TrafficSimulatorService
    participant DB as MySQL
    participant BUS as AlertEventBus
    UI->>API: POST /simulator/start
    API->>SIM: 启动定时任务
    loop 每 intervalSeconds 秒（逻辑时钟 +15 分钟）
        SIM->>DB: 写入全网启用卡口的流量记录
        SIM->>DB: 按拥堵等级生成 REALTIME 预警（防重复）
        SIM->>BUS: publishTrafficUpdated
        BUS-->>UI: WebSocket /topic/alerts 推送 TRAFFIC_UPDATED
        UI->>UI: 300ms 防抖，原地刷新
    end
```

## 后端实现

### TrafficSimulatorService
- 由单线程 `ScheduledExecutorService` 驱动；**默认不自动启动**，最多运行 `maxTicks=200` 轮后自动停止。
- 每轮把逻辑时钟推进 **15 分钟**，为全网启用卡口生成流量、车速、占有率三项数据，使用双峰（早晚高峰）动量平滑仿真。
- 拥堵等级判定复用 `StationController.evaluateCongestionLevel`；按需生成 `REALTIME` 类型的待处理预警，同一卡口已有待处理预警时不重复生成。
- 在内存中记录本次模拟生成的 `simulatedRecordIds` 和 `simulatedAlertIds`，重置时只删除这些数据，**初始种子数据和手动导入的 CSV 数据都会保留**。

### SimulatorController
- 5 个接口都需要 JWT 鉴权，`ADMIN` 和 `DISPATCHER` 角色均可操作。
- `start` / `stop` / `step` / `reset` 会写入 `sys_audit_log`，操作类型分别为 `START_SIMULATOR` / `STOP_SIMULATOR` / `STEP_SIMULATOR` / `RESET_SIMULATOR`。

### AlertEventBus.publishTrafficUpdated
- 每轮采集完成后，或重置清理缓存后，通过 WebSocket `/topic/alerts` 广播 `TRAFFIC_UPDATED` 事件。
- 前端 `wsClient.js` 收到后分发 `utfp-alert-event` 浏览器事件；大屏经 **300ms 防抖**后原地刷新，当前选中的卡口和地图缩放视角都不会丢失。

## 接口清单

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/simulator/status` | 查询运行状态、虚拟时刻、累计采集数和可清理的模拟数据统计 |
| POST | `/api/v1/simulator/start` | 启动定时采集。可选请求体 `{"intervalSeconds":5,"generateAlerts":true}`，间隔 2~60 秒，默认 5 秒；运行中再次调用会平滑更新配置 |
| POST | `/api/v1/simulator/stop` | 暂停定时采集，保留已记录的模拟数据统计 |
| POST | `/api/v1/simulator/step` | 手动单步推进 1 轮（+15 分钟）。可选请求体 `{"generateAlerts":true}` |
| POST | `/api/v1/simulator/reset` | 停止定时任务，删除本次模拟生成的流量记录和预警工单，清空大屏缓存并广播刷新事件 |

## 调用示例（PowerShell）

> [!NOTE]
> 引擎累计执行满 `maxTicks=200` 轮后，`start` / `step` 不会再推进，需要先调用 `reset` 清理。

```powershell
# 1. 登录获取 Token
$login = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/auth/login `
  -ContentType 'application/json' -Body '{"username":"admin","password":"admin123"}'
$token = $login.data.token
$headers = @{ Authorization = "Bearer $token" }

# 2. 以 3 秒间隔启动模拟
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/simulator/start `
  -Headers $headers -ContentType 'application/json' -Body '{"intervalSeconds":3,"generateAlerts":true}'

# 3. 查询状态 / 重置
Invoke-RestMethod -Uri http://127.0.0.1:8080/api/v1/simulator/status -Headers $headers
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/simulator/reset -Headers $headers
```
