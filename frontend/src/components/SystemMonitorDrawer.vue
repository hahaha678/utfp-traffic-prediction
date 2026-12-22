<template>
  <el-drawer
    :model-value="modelValue"
    direction="rtl"
    size="860px"
    :destroy-on-close="false"
    :class="['system-monitor-drawer', isDark ? 'is-dark' : 'is-light']"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="drawer-header">
        <div class="drawer-title-group">
          <span :class="['live-dot', autoRefresh ? 'is-polling' : '']"></span>
          <div>
            <div class="drawer-title">系统运行态可观测性监控</div>
            <div class="drawer-subtitle">JVM · HTTP 延迟 · 缓存与中间件 · 受管线程池 · 削峰管道 · 慢接口追踪</div>
          </div>
        </div>
        <div class="drawer-controls">
          <label class="poll-switch-wrap">
            <span class="poll-label">5s 自动轮询</span>
            <el-switch v-model="autoRefresh" size="small" />
          </label>
          <el-button
            size="small"
            type="primary"
            plain
            :loading="loading"
            @click="fetchObservability({ manual: true })"
          >
            刷新
          </el-button>
        </div>
      </div>
    </template>

    <div :class="['monitor-body', isDark ? 'is-dark' : 'is-light']">
      <el-alert
        v-if="errorMsg"
        :title="errorMsg"
        type="error"
        show-icon
        :closable="false"
        class="monitor-alert"
      >
        <template #default>
          <div class="error-retry-row">
            <span>{{ obsData ? '当前展示上一次成功采样的快照数据，可点击重试。' : '无法获取后端运行态指标，请检查服务连接后重试。' }}</span>
            <el-button size="small" type="danger" plain @click="fetchObservability({ manual: true })">
              立即重试
            </el-button>
          </div>
        </template>
      </el-alert>

      <div v-if="!obsData && loading" class="loading-skeleton">
        <el-skeleton :rows="10" animated />
      </div>

      <el-empty
        v-else-if="!obsData && !loading"
        description="暂无可观测性监控数据"
      >
        <el-button type="primary" size="small" @click="fetchObservability({ manual: true })">
          重新加载
        </el-button>
      </el-empty>

      <template v-else-if="obsData">
        <!-- 1. 顶部摘要：TraceId、采样时间与 HTTP 概览 -->
        <section class="monitor-section">
          <div class="summary-meta-bar">
            <div class="meta-chip">
              <span class="meta-chip-label">当前 TraceId</span>
              <button
                v-if="obsData.traceId"
                type="button"
                class="trace-copy-btn"
                title="点击复制 TraceId"
                @click="copyTraceId(obsData.traceId)"
              >
                <span class="mono-text">{{ obsData.traceId }}</span>
                <span class="copy-hint">复制</span>
              </button>
              <span v-else class="mono-text muted">--</span>
            </div>
            <div class="meta-chip">
              <span class="meta-chip-label">采样时间</span>
              <span class="mono-text">{{ formatDateTime(obsData.timestamp) }}</span>
            </div>
          </div>

          <div class="kpi-grid kpi-grid-4">
            <div class="kpi-tile">
              <div class="kpi-tile-label">HTTP 总请求数</div>
              <div class="kpi-tile-value">{{ formatInt(httpMetrics.totalRequests) }}</div>
              <div class="kpi-tile-sub">已采样 API 调用</div>
            </div>
            <div class="kpi-tile">
              <div class="kpi-tile-label">平均响应耗时</div>
              <div class="kpi-tile-value">
                {{ formatDecimal(httpMetrics.avgLatencyMs, 1) }}
                <small>ms</small>
              </div>
              <div class="kpi-tile-sub">全接口平均延迟</div>
            </div>
            <div class="kpi-tile">
              <div class="kpi-tile-label">最大响应耗时</div>
              <div class="kpi-tile-value" :class="{ 'text-warn': isSlowLatency(httpMetrics.maxLatencyMs) }">
                {{ formatDecimal(httpMetrics.maxLatencyMs, 1) }}
                <small>ms</small>
              </div>
              <div class="kpi-tile-sub">峰值接口延迟</div>
            </div>
            <div class="kpi-tile">
              <div class="kpi-tile-label">慢接口累计</div>
              <div
                class="kpi-tile-value"
                :class="{ 'text-danger': Number(httpMetrics.slowRequestTotal) > 0 }"
              >
                {{ formatInt(httpMetrics.slowRequestTotal) }}
              </div>
              <div class="kpi-tile-sub">阈值 ≥ {{ formatInt(httpMetrics.slowRequestThresholdMs ?? 500) }} ms</div>
            </div>
          </div>
        </section>

        <!-- 2. JVM 运行态 -->
        <section class="monitor-section">
          <div class="section-header">
            <h4 class="section-title">JVM 运行态</h4>
            <span class="section-badge">
              Uptime：{{ formatUptime(jvmMetrics.uptimeSeconds) }} · {{ jvmMetrics.availableProcessors ?? '--' }} 核
            </span>
          </div>

          <div class="panel-card">
            <div class="progress-block">
              <div class="progress-label-row">
                <span class="progress-name">堆内存使用（Heap）</span>
                <span class="progress-stat mono-text">
                  {{ formatDecimal(jvmMetrics.heapUsedMb, 1) }} / {{ formatDecimal(jvmMetrics.heapMaxMb, 1) }} MB
                  （{{ heapPercentLabel }}）
                </span>
              </div>
              <el-progress
                :percentage="heapPercent"
                :color="percentColor(heapPercent, 70, 85)"
                :stroke-width="10"
                :show-text="false"
              />
            </div>

            <div class="cpu-row">
              <div class="progress-block">
                <div class="progress-label-row">
                  <span class="progress-name">系统 CPU 负载</span>
                  <span class="progress-stat mono-text">{{ systemCpuLabel }}</span>
                </div>
                <el-progress
                  :percentage="systemCpuPercent"
                  :color="percentColor(systemCpuPercent, 70, 85)"
                  :stroke-width="8"
                  :show-text="false"
                />
              </div>

              <div class="progress-block">
                <div class="progress-label-row">
                  <span class="progress-name">JVM 进程 CPU 负载</span>
                  <span class="progress-stat mono-text">{{ processCpuLabel }}</span>
                </div>
                <el-progress
                  :percentage="processCpuPercent"
                  :color="percentColor(processCpuPercent, 65, 85)"
                  :stroke-width="8"
                  :show-text="false"
                />
              </div>
            </div>

            <div class="mini-stat-grid mini-stat-grid-4">
              <div class="mini-stat">
                <span class="mini-stat-label">非堆内存</span>
                <strong class="mono-text">{{ formatDecimal(jvmMetrics.nonHeapUsedMb, 1) }} MB</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">可用处理器</span>
                <strong class="mono-text">{{ jvmMetrics.availableProcessors ?? '--' }} 核</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">GC 累计次数</span>
                <strong class="mono-text">{{ formatInt(jvmMetrics.gcCount) }} 次</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">GC 累计耗时</span>
                <strong class="mono-text">{{ formatInt(jvmMetrics.gcTimeMs) }} ms</strong>
              </div>
            </div>
          </div>
        </section>

        <!-- 3. 缓存与中间件 -->
        <section class="monitor-section">
          <div class="section-header">
            <h4 class="section-title">缓存与中间件状态</h4>
            <div class="inline-tags">
              <el-tag size="small" :type="mwMetrics.redisOnline ? 'success' : 'info'" effect="plain">
                {{ mwMetrics.redisOnline ? 'Redis 在线' : 'Caffeine 本地降级' }}
              </el-tag>
              <el-tag size="small" :type="mwMetrics.aiConfigured ? 'primary' : 'warning'" effect="plain">
                {{ mwMetrics.aiConfigured ? 'AI 已配置' : '规则兜底' }}
              </el-tag>
            </div>
          </div>

          <div class="panel-card">
            <div class="progress-block">
              <div class="progress-label-row">
                <span class="progress-name">热点缓存命中率</span>
                <span class="progress-stat mono-text">{{ cacheHitRateLabel }}</span>
              </div>
              <el-progress
                :percentage="cacheHitPercent"
                :color="cacheHitColor(cacheHitPercent)"
                :stroke-width="10"
                :show-text="false"
              />
            </div>

            <div class="mini-stat-grid mini-stat-grid-4">
              <div class="mini-stat">
                <span class="mini-stat-label">缓存命中 (Hits)</span>
                <strong class="mono-text text-success">{{ formatInt(cacheMetrics.hits) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">未命中 (Misses)</span>
                <strong class="mono-text">{{ formatInt(cacheMetrics.misses) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">回源 DB 加载</span>
                <strong class="mono-text">{{ formatInt(cacheMetrics.dbLoads) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">SingleFlight 合并</span>
                <strong class="mono-text text-primary">{{ formatInt(cacheMetrics.singleFlightCoalesced) }}</strong>
              </div>
            </div>

            <div class="mw-detail-grid">
              <div class="mw-detail-item">
                <span class="mw-detail-label">缓存模式</span>
                <span class="mono-text">{{ mwMetrics.cacheMode || '--' }}</span>
              </div>
              <div class="mw-detail-item">
                <span class="mw-detail-label">事件总线</span>
                <span class="mono-text">
                  {{ mwMetrics.eventBusMode || '--' }}
                  （已发布 {{ formatInt(mwMetrics.eventsPublished) }}）
                </span>
              </div>
              <div class="mw-detail-item">
                <span class="mw-detail-label">AI 引擎</span>
                <span class="mono-text">{{ mwMetrics.aiEngine || '--' }}</span>
              </div>
              <div class="mw-detail-item">
                <span class="mw-detail-label">DeepSeek 限流余量</span>
                <span class="mono-text">{{ mwMetrics.deepseekRateLimitAvailable ?? '--' }}</span>
              </div>
            </div>

            <div class="cb-row">
              <span class="cb-row-label">熔断器状态</span>
              <div class="cb-tag-list">
                <el-tag
                  v-for="cb in circuitBreakerList"
                  :key="cb.name"
                  size="small"
                  :type="cbTagType(cb.state)"
                  effect="light"
                >
                  {{ cb.label }}：{{ cb.state }}
                </el-tag>
              </div>
            </div>
          </div>
        </section>

        <!-- 4. 受管线程池 -->
        <section class="monitor-section">
          <div class="section-header">
            <h4 class="section-title">受管线程池水位（{{ threadPoolList.length }} 组）</h4>
            <span class="section-badge">活跃线程 + 任务队列双指标</span>
          </div>

          <div v-if="threadPoolList.length" class="pool-grid">
            <div v-for="pool in threadPoolList" :key="pool.key" class="panel-card pool-card">
              <div class="pool-card-head">
                <div>
                  <div class="pool-title">{{ pool.label }}</div>
                  <div class="pool-key mono-text">{{ pool.key }}</div>
                </div>
                <el-tag size="small" :type="poolStatusType(pool)" effect="plain">
                  已完成 {{ formatInt(pool.completedTaskCount) }}
                </el-tag>
              </div>

              <div class="progress-block">
                <div class="progress-label-row">
                  <span class="progress-name">活跃线程</span>
                  <span class="progress-stat mono-text">{{ pool.active }} / {{ pool.maxPoolSize }}</span>
                </div>
                <el-progress
                  :percentage="calcPercent(pool.active, pool.maxPoolSize)"
                  :color="percentColor(calcPercent(pool.active, pool.maxPoolSize), 65, 85)"
                  :stroke-width="7"
                  :show-text="false"
                />
              </div>

              <div class="progress-block">
                <div class="progress-label-row">
                  <span class="progress-name">队列积压</span>
                  <span class="progress-stat mono-text">{{ pool.queueSize }} / {{ pool.queueCapacity }}</span>
                </div>
                <el-progress
                  :percentage="calcPercent(pool.queueSize, pool.queueCapacity)"
                  :color="percentColor(calcPercent(pool.queueSize, pool.queueCapacity), 50, 80)"
                  :stroke-width="7"
                  :show-text="false"
                />
              </div>

              <div class="pool-foot mono-text">
                <span>核心线程 {{ pool.corePoolSize }}</span>
                <span>当前池大小 {{ pool.poolSize }}</span>
                <span>最大线程 {{ pool.maxPoolSize }}</span>
              </div>
            </div>
          </div>
          <div v-else class="panel-card empty-hint">暂无受管线程池统计数据</div>
        </section>

        <!-- 5. 异步上报削峰队列 -->
        <section class="monitor-section">
          <div class="section-header">
            <h4 class="section-title">异步上报削峰队列（Traffic Ingest）</h4>
            <span class="section-badge mono-text">
              可用许可 {{ formatInt(ingestMetrics.availablePermits) }}
            </span>
          </div>

          <div class="panel-card">
            <div class="progress-block">
              <div class="progress-label-row">
                <span class="progress-name">待刷盘队列水位</span>
                <span class="progress-stat mono-text">
                  {{ formatInt(ingestMetrics.queueSize) }} / {{ formatInt(ingestMetrics.queueCapacity) }}
                  （{{ ingestUsagePercent.toFixed(1) }}%）
                </span>
              </div>
              <el-progress
                :percentage="ingestUsagePercent"
                :color="percentColor(ingestUsagePercent, 60, 85)"
                :stroke-width="9"
                :show-text="false"
              />
            </div>

            <div class="mini-stat-grid mini-stat-grid-3">
              <div class="mini-stat">
                <span class="mini-stat-label">累计受理 (Accepted)</span>
                <strong class="mono-text">{{ formatInt(ingestMetrics.acceptedCount) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">批量落库 (Flushed)</span>
                <strong class="mono-text text-success">{{ formatInt(ingestMetrics.flushedCount) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">刷盘批次 (Batches)</span>
                <strong class="mono-text">{{ formatInt(ingestMetrics.batchFlushes) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">幂等去重 (Dedup)</span>
                <strong class="mono-text">{{ formatInt(ingestMetrics.deduplicatedCount) }}</strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">落库失败 (Failed)</span>
                <strong
                  class="mono-text"
                  :class="{ 'text-danger': Number(ingestMetrics.failedCount) > 0 }"
                >
                  {{ formatInt(ingestMetrics.failedCount) }}
                </strong>
              </div>
              <div class="mini-stat">
                <span class="mini-stat-label">满载拒收 (Rejected)</span>
                <strong
                  class="mono-text"
                  :class="{ 'text-danger': Number(ingestMetrics.rejectedCount) > 0 }"
                >
                  {{ formatInt(ingestMetrics.rejectedCount) }}
                </strong>
              </div>
            </div>
          </div>
        </section>

        <!-- 6. 最近慢接口追踪表 -->
        <section class="monitor-section">
          <div class="section-header">
            <h4 class="section-title">最近慢接口追踪（Slow Requests）</h4>
            <span class="section-badge">
              共 {{ slowRequests.length }} 条 · 阈值 ≥ {{ formatInt(httpMetrics.slowRequestThresholdMs ?? 500) }} ms
            </span>
          </div>

          <div class="panel-card table-card">
            <el-table
              v-if="slowRequests.length"
              :data="slowRequests"
              size="small"
              class="slow-table"
              max-height="280"
            >
              <el-table-column prop="method" label="方法" width="76">
                <template #default="{ row }">
                  <el-tag size="small" :type="methodTagType(row.method)" effect="plain">
                    {{ row.method || '-' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="uri" label="接口路径" min-width="180" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="mono-text">{{ row.uri || '-' }}</span>
                </template>
              </el-table-column>
              <el-table-column prop="status" label="状态" width="72" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="statusTagType(row.status)" effect="light">
                    {{ row.status ?? '-' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="elapsedMs" label="耗时" width="88" align="right">
                <template #default="{ row }">
                  <span class="mono-text text-danger slow-ms">{{ formatInt(row.elapsedMs) }} ms</span>
                </template>
              </el-table-column>
              <el-table-column prop="timestamp" label="时间" width="150">
                <template #default="{ row }">
                  <span class="mono-text time-cell">{{ formatDateTime(row.timestamp) }}</span>
                </template>
              </el-table-column>
              <el-table-column prop="traceId" label="TraceId（点击复制）" width="166">
                <template #default="{ row }">
                  <button
                    v-if="row.traceId"
                    type="button"
                    class="trace-copy-btn compact"
                    title="点击复制 TraceId"
                    @click="copyTraceId(row.traceId)"
                  >
                    <span class="mono-text">{{ row.traceId }}</span>
                  </button>
                  <span v-else class="muted">--</span>
                </template>
              </el-table-column>
            </el-table>
            <div v-else class="empty-hint">
              当前暂无超过 {{ formatInt(httpMetrics.slowRequestThresholdMs ?? 500) }} ms 的慢接口记录，接口响应良好。
            </div>
          </div>
        </section>
      </template>
    </div>
  </el-drawer>
</template>

<script setup>
import { computed, onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../api/http'

const props = defineProps({
  modelValue: {
    type: Boolean,
    default: false
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const emit = defineEmits(['update:modelValue'])

const POLL_INTERVAL_MS = 5000

const POOL_LABELS = {
  aiSseExecutor: 'AI SSE 流式推理池',
  ingestConsumerExecutor: '交通数据削峰落库池',
  asyncAuditExecutor: '异步安全审计池',
  alertEventExecutor: '预警事件分发池',
  trafficIngestExecutor: '交通数据削峰落库池',
  auditLogExecutor: '异步安全审计池'
}

const CB_LABELS = {
  pythonPredict: 'Python 预测服务',
  deepseekAi: 'DeepSeek AI 服务'
}

const obsData = ref(null)
const loading = ref(false)
const errorMsg = ref('')
const autoRefresh = ref(true)

let pollTimer = null
let isFetching = false
let isUnmounted = false

const jvmMetrics = computed(() => obsData.value?.jvm || {})
const httpMetrics = computed(() => obsData.value?.http || {})
const mwMetrics = computed(() => obsData.value?.middleware || {})
const cacheMetrics = computed(() => mwMetrics.value?.cacheMetrics || {})
const ingestMetrics = computed(() => obsData.value?.ingest || {})
const slowRequests = computed(() =>
  Array.isArray(obsData.value?.slowRequests) ? obsData.value.slowRequests : []
)

const heapPercent = computed(() => {
  const pct = Number(jvmMetrics.value.heapUsagePercent)
  if (Number.isFinite(pct)) return clampPercent(pct)
  return calcPercent(jvmMetrics.value.heapUsedMb, jvmMetrics.value.heapMaxMb)
})

const heapPercentLabel = computed(() => {
  const used = jvmMetrics.value.heapUsedMb
  const pct = jvmMetrics.value.heapUsagePercent
  if (used == null && pct == null) return '--'
  return `${heapPercent.value.toFixed(1)}%`
})

const systemCpuPercent = computed(() => {
  const val = Number(jvmMetrics.value.systemCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? clampPercent(val) : 0
})

const systemCpuLabel = computed(() => {
  const val = Number(jvmMetrics.value.systemCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? `${val.toFixed(1)}%` : '--'
})

const processCpuPercent = computed(() => {
  const val = Number(jvmMetrics.value.processCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? clampPercent(val) : 0
})

const processCpuLabel = computed(() => {
  const val = Number(jvmMetrics.value.processCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? `${val.toFixed(1)}%` : '--'
})

const cacheHitPercent = computed(() => {
  const raw = cacheMetrics.value.hitRate
  if (raw == null || raw === '') return 0
  const num = Number(String(raw).replace(/%$/, ''))
  if (!Number.isFinite(num) || num < 0) return 0
  if (num > 0 && num <= 1) {
    const hits = Number(cacheMetrics.value.hits)
    const misses = Number(cacheMetrics.value.misses)
    if (Number.isFinite(hits) && Number.isFinite(misses) && hits + misses > 0) {
      const expected = (hits / (hits + misses)) * 100
      return clampPercent(Math.abs(num - expected) < Math.abs(num * 100 - expected) ? num : num * 100)
    }
    return clampPercent(num * 100)
  }
  return clampPercent(num)
})

const cacheHitRateLabel = computed(() => {
  const raw = cacheMetrics.value.hitRate
  if (raw == null || raw === '') return '--'
  return `${cacheHitPercent.value.toFixed(2)}%`
})

const circuitBreakerList = computed(() => {
  const raw = mwMetrics.value.circuitBreakers
  if (!raw || typeof raw !== 'object') {
    return [
      { name: 'pythonPredict', label: CB_LABELS.pythonPredict, state: 'UNKNOWN' },
      { name: 'deepseekAi', label: CB_LABELS.deepseekAi, state: 'UNKNOWN' }
    ]
  }
  const entries = Object.entries(raw)
  if (!entries.length) {
    return [
      { name: 'pythonPredict', label: CB_LABELS.pythonPredict, state: 'UNKNOWN' },
      { name: 'deepseekAi', label: CB_LABELS.deepseekAi, state: 'UNKNOWN' }
    ]
  }
  return entries.map(([name, state]) => ({
    name,
    label: CB_LABELS[name] || name,
    state: String(state || 'UNKNOWN').toUpperCase()
  }))
})

const threadPoolList = computed(() => {
  const raw = mwMetrics.value.threadPools
  if (!raw || typeof raw !== 'object') return []
  return Object.entries(raw)
    .filter(([, info]) => info && typeof info === 'object')
    .map(([key, info]) => ({
      key,
      label: POOL_LABELS[key] || key,
      active: toSafeNumber(info.active ?? info.activeCount),
      poolSize: toSafeNumber(info.poolSize),
      corePoolSize: toSafeNumber(info.corePoolSize),
      maxPoolSize: toSafeNumber(info.maxPoolSize),
      queueSize: toSafeNumber(info.queueSize),
      queueCapacity: toSafeNumber(info.queueCapacity),
      completedTaskCount: toSafeNumber(info.completedTaskCount)
    }))
})

const ingestUsagePercent = computed(() =>
  calcPercent(ingestMetrics.value.queueSize, ingestMetrics.value.queueCapacity)
)

function toSafeNumber(val) {
  const n = Number(val)
  return Number.isFinite(n) && n >= 0 ? n : 0
}

function clampPercent(val) {
  const n = Number(val)
  if (!Number.isFinite(n) || n <= 0) return 0
  return Math.min(100, Number(n.toFixed(2)))
}

function calcPercent(part, total) {
  const p = Number(part)
  const t = Number(total)
  if (!Number.isFinite(p) || !Number.isFinite(t) || t <= 0) return 0
  return clampPercent((p / t) * 100)
}

function percentColor(pct, warnThreshold = 70, dangerThreshold = 85) {
  if (pct >= dangerThreshold) return '#ef4444'
  if (pct >= warnThreshold) return '#f59e0b'
  return '#22c55e'
}

function cacheHitColor(pct) {
  if (pct >= 80) return '#22c55e'
  if (pct >= 50) return '#f59e0b'
  return '#64748b'
}

function cbTagType(state) {
  if (state === 'CLOSED') return 'success'
  if (state === 'HALF_OPEN') return 'warning'
  if (state === 'OPEN' || state === 'FORCED_OPEN') return 'danger'
  return 'info'
}

function poolStatusType(pool) {
  const activePct = calcPercent(pool.active, pool.maxPoolSize)
  const queuePct = calcPercent(pool.queueSize, pool.queueCapacity)
  if (activePct >= 85 || queuePct >= 80) return 'danger'
  if (activePct >= 60 || queuePct > 0) return 'warning'
  return 'success'
}

function methodTagType(method) {
  const m = String(method || '').toUpperCase()
  if (m === 'GET') return 'success'
  if (m === 'POST') return 'primary'
  if (m === 'PUT' || m === 'PATCH') return 'warning'
  if (m === 'DELETE') return 'danger'
  return 'info'
}

function statusTagType(status) {
  const s = Number(status)
  if (s >= 500) return 'danger'
  if (s >= 400) return 'warning'
  if (s >= 200 && s < 300) return 'success'
  return 'info'
}

function isSlowLatency(ms) {
  const val = Number(ms)
  const threshold = Number(httpMetrics.value.slowRequestThresholdMs) || 500
  return Number.isFinite(val) && val >= threshold
}

function formatInt(val) {
  if (val === null || val === undefined || val === '') return '--'
  const num = Number(val)
  if (!Number.isFinite(num)) return '--'
  return Math.round(num).toLocaleString()
}

function formatDecimal(val, digits = 1) {
  if (val === null || val === undefined || val === '') return '--'
  const num = Number(val)
  if (!Number.isFinite(num)) return '--'
  return num.toFixed(digits)
}

function formatUptime(seconds) {
  const sec = Number(seconds)
  if (!Number.isFinite(sec) || sec < 0) return '--'
  const total = Math.floor(sec)
  const days = Math.floor(total / 86400)
  const hours = Math.floor((total % 86400) / 3600)
  const mins = Math.floor((total % 3600) / 60)
  const remSec = total % 60
  if (days > 0) return `${days}d ${hours}h ${mins}m`
  if (hours > 0) return `${hours}h ${mins}m ${remSec}s`
  if (mins > 0) return `${mins}m ${remSec}s`
  return `${remSec}s`
}

function formatDateTime(val) {
  if (!val) return '--'
  const str = String(val).replace('T', ' ')
  return str.replace(/(\.\d+)?([+-]\d{2}:?\d{2}|Z)$/, '').slice(0, 19)
}

async function copyTraceId(traceId) {
  if (!traceId) return
  const text = String(traceId)
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
    } else {
      const textarea = document.createElement('textarea')
      textarea.value = text
      textarea.style.position = 'fixed'
      textarea.style.left = '-9999px'
      document.body.appendChild(textarea)
      textarea.select()
      document.execCommand('copy')
      document.body.removeChild(textarea)
    }
    ElMessage.success(`已复制 TraceId: ${text}`)
  } catch {
    ElMessage.warning(`复制失败，请手动复制：${text}`)
  }
}

async function fetchObservability({ manual = false } = {}) {
  if (isUnmounted || isFetching) return
  isFetching = true
  loading.value = true
  try {
    const data = await http.get('/system/observability', { suppressErrorToast: true })
    if (isUnmounted) return
    if (data && typeof data === 'object') {
      obsData.value = data
      errorMsg.value = ''
    } else {
      errorMsg.value = '监控接口返回数据格式异常'
    }
  } catch (err) {
    if (isUnmounted) return
    const status = err?.response?.status
    const traceId = err?.response?.headers?.['x-trace-id'] || err?.response?.data?.traceId
    const baseMsg = err?.response?.data?.message || err?.message || '获取运行监控数据失败'
    const tracePart = (!status || status >= 500) && traceId ? ` (TraceId: ${traceId})` : ''
    errorMsg.value = `${baseMsg}${tracePart}`
    if (manual) {
      ElMessage.error(errorMsg.value)
    }
  } finally {
    isFetching = false
    if (!isUnmounted) {
      loading.value = false
    }
  }
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

function startPolling() {
  stopPolling()
  if (!props.modelValue || !autoRefresh.value || isUnmounted) return
  pollTimer = setInterval(() => {
    if (!props.modelValue || isUnmounted) {
      stopPolling()
      return
    }
    fetchObservability({ manual: false })
  }, POLL_INTERVAL_MS)
}

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) {
      fetchObservability({ manual: false })
      if (autoRefresh.value) {
        startPolling()
      }
    } else {
      stopPolling()
    }
  },
  { immediate: true }
)

watch(autoRefresh, (enabled) => {
  if (enabled && props.modelValue) {
    startPolling()
  } else {
    stopPolling()
  }
})

onUnmounted(() => {
  isUnmounted = true
  stopPolling()
})
</script>

<style scoped>
.drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  flex-wrap: wrap;
}
.drawer-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}
.live-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #94a3b8;
  flex-shrink: 0;
}
.live-dot.is-polling {
  background: #22c55e;
  box-shadow: 0 0 0 3px rgba(34, 197, 94, 0.24);
  animation: monitor-pulse 1.8s ease-in-out infinite;
}
@keyframes monitor-pulse {
  0% {
    box-shadow: 0 0 0 0 rgba(34, 197, 94, 0.55);
  }
  70% {
    box-shadow: 0 0 0 6px rgba(34, 197, 94, 0);
  }
  100% {
    box-shadow: 0 0 0 0 rgba(34, 197, 94, 0);
  }
}
.drawer-title {
  font-size: 16px;
  font-weight: 700;
  line-height: 1.3;
}
.drawer-subtitle {
  font-size: 11px;
  color: #64748b;
  margin-top: 2px;
}
.drawer-controls {
  display: flex;
  align-items: center;
  gap: 12px;
}
.poll-switch-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  user-select: none;
}
.poll-label {
  font-size: 12px;
  color: #475569;
}

.monitor-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
  color: #0f172a;
}
.monitor-body.is-dark {
  color: #e2e8f0;
}
.monitor-alert {
  margin-bottom: 4px;
}
.error-retry-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 4px;
  flex-wrap: wrap;
}
.loading-skeleton {
  padding: 12px 4px;
}

.monitor-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.section-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.section-title {
  margin: 0;
  font-size: 14px;
  font-weight: 700;
}
.section-badge {
  font-size: 12px;
  color: #64748b;
}
.is-dark .section-badge {
  color: #94a3b8;
}
.inline-tags {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.summary-meta-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
}
.is-dark .summary-meta-bar {
  background: #111c33;
  border-color: #1e293b;
}
.meta-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}
.meta-chip-label {
  color: #64748b;
  font-weight: 500;
}
.is-dark .meta-chip-label {
  color: #94a3b8;
}
.trace-copy-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border-radius: 6px;
  border: 1px solid #cbd5e1;
  background: #ffffff;
  color: #1d4ed8;
  font-size: 12px;
  cursor: pointer;
  transition: all 0.16s ease;
}
.trace-copy-btn:hover {
  border-color: #2563eb;
  background: #eff6ff;
}
.is-dark .trace-copy-btn {
  background: #1e293b;
  border-color: #334155;
  color: #38bdf8;
}
.is-dark .trace-copy-btn:hover {
  border-color: #38bdf8;
  background: #273549;
}
.trace-copy-btn.compact {
  padding: 2px 6px;
  font-size: 11px;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
}
.copy-hint {
  font-size: 11px;
  opacity: 0.78;
}

.kpi-grid {
  display: grid;
  gap: 10px;
}
.kpi-grid-4 {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
.kpi-tile {
  padding: 11px 12px;
  border-radius: 10px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
}
.is-dark .kpi-tile {
  background: #0f172a;
  border-color: #1e293b;
}
.kpi-tile-label {
  font-size: 12px;
  color: #64748b;
}
.is-dark .kpi-tile-label {
  color: #94a3b8;
}
.kpi-tile-value {
  margin-top: 4px;
  font-size: 20px;
  font-weight: 700;
  color: #0f172a;
}
.is-dark .kpi-tile-value {
  color: #38bdf8;
}
.kpi-tile-value small {
  font-size: 12px;
  font-weight: 500;
  margin-left: 2px;
}
.kpi-tile-sub {
  margin-top: 3px;
  font-size: 11px;
  color: #94a3b8;
}

.panel-card {
  padding: 13px 14px;
  border-radius: 10px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.is-dark .panel-card {
  background: #0f172a;
  border-color: #1e293b;
}
.table-card {
  padding: 8px 10px;
}

.progress-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.progress-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.progress-name {
  color: #475569;
  font-weight: 500;
}
.is-dark .progress-name {
  color: #cbd5e1;
}
.progress-stat {
  font-weight: 600;
}
.cpu-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.mini-stat-grid {
  display: grid;
  gap: 8px;
}
.mini-stat-grid-4 {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
.mini-stat-grid-3 {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}
.mini-stat {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 8px 10px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px solid #eef2f7;
}
.is-dark .mini-stat {
  background: #162033;
  border-color: #1e293b;
}
.mini-stat-label {
  font-size: 11px;
  color: #64748b;
}
.is-dark .mini-stat-label {
  color: #94a3b8;
}
.mini-stat strong {
  font-size: 14px;
}

.mw-detail-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 14px;
  padding-top: 2px;
}
.mw-detail-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  padding: 6px 0;
  border-bottom: 1px dashed #e2e8f0;
}
.is-dark .mw-detail-item {
  border-bottom-color: #1e293b;
}
.mw-detail-label {
  color: #64748b;
  flex-shrink: 0;
}
.is-dark .mw-detail-label {
  color: #94a3b8;
}

.cb-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.cb-row-label {
  font-size: 12px;
  color: #64748b;
  font-weight: 500;
}
.is-dark .cb-row-label {
  color: #94a3b8;
}
.cb-tag-list {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.pool-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.pool-card {
  gap: 10px;
}
.pool-card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}
.pool-title {
  font-size: 13px;
  font-weight: 700;
}
.pool-key {
  font-size: 11px;
  color: #64748b;
  margin-top: 2px;
}
.is-dark .pool-key {
  color: #94a3b8;
}
.pool-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 11px;
  color: #64748b;
  padding-top: 4px;
  border-top: 1px dashed #e2e8f0;
}
.is-dark .pool-foot {
  color: #94a3b8;
  border-top-color: #1e293b;
}

.empty-hint {
  font-size: 12px;
  color: #64748b;
  text-align: center;
  padding: 16px 8px;
}
.is-dark .empty-hint {
  color: #94a3b8;
}
.mono-text {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
.muted {
  color: #94a3b8;
}
.text-success {
  color: #16a34a !important;
}
.is-dark .text-success {
  color: #4ade80 !important;
}
.text-primary {
  color: #2563eb !important;
}
.is-dark .text-primary {
  color: #38bdf8 !important;
}
.text-warn {
  color: #d97706 !important;
}
.is-dark .text-warn {
  color: #fbbf24 !important;
}
.text-danger {
  color: #dc2626 !important;
}
.is-dark .text-danger {
  color: #f87171 !important;
}
.slow-ms {
  font-weight: 700;
}
.time-cell {
  font-size: 11px;
}

.is-dark :deep(.el-progress-bar__outer) {
  background-color: #1e293b;
}
.is-dark :deep(.el-table) {
  --el-table-bg-color: #0f172a;
  --el-table-tr-bg-color: #0f172a;
  --el-table-header-bg-color: #162033;
  --el-table-row-hover-bg-color: #1e293b;
  --el-table-border-color: #1e293b;
  --el-table-text-color: #e2e8f0;
  --el-table-header-text-color: #cbd5e1;
  background-color: #0f172a;
  color: #e2e8f0;
}
.is-dark :deep(.el-table th.el-table__cell) {
  background-color: #162033;
}

@media (max-width: 720px) {
  .kpi-grid-4,
  .mini-stat-grid-4 {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .cpu-row,
  .mw-detail-grid,
  .pool-grid,
  .mini-stat-grid-3 {
    grid-template-columns: 1fr;
  }
}
</style>

<style>
.system-monitor-drawer {
  max-width: 94vw !important;
}
.system-monitor-drawer .el-drawer__header {
  margin-bottom: 0;
  padding: 14px 18px;
  border-bottom: 1px solid #e2e8f0;
}
.system-monitor-drawer .el-drawer__body {
  padding: 16px 18px 22px;
  background: #f8fafc;
}
.system-monitor-drawer.is-dark {
  background: #0b1220 !important;
  color: #e2e8f0;
}
.system-monitor-drawer.is-dark .el-drawer__header {
  background: #0f172a;
  border-bottom-color: #1e293b;
  color: #f1f5f9;
}
.system-monitor-drawer.is-dark .drawer-subtitle,
.system-monitor-drawer.is-dark .poll-label {
  color: #94a3b8;
}
.system-monitor-drawer.is-dark .el-drawer__close-btn {
  color: #cbd5e1;
}
.system-monitor-drawer.is-dark .el-drawer__close-btn:hover {
  color: #38bdf8;
}
.system-monitor-drawer.is-dark .el-drawer__body {
  background: #0b1220;
}
</style>
