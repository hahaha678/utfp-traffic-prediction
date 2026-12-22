<template>
  <div :class="['monitor-group', isDark ? 'is-dark' : 'is-light']">
    <!-- 1. 顶部摘要：TraceId、采样时间与 HTTP 概览 -->
    <section class="monitor-section">
      <div class="summary-meta-bar">
        <div class="meta-chip">
          <span class="meta-chip-label">当前 TraceId</span>
          <button
            v-if="traceId"
            type="button"
            class="trace-copy-btn"
            title="点击复制 TraceId"
            @click="copyTraceId(traceId)"
          >
            <span class="mono-text">{{ traceId }}</span>
            <span class="copy-hint">复制</span>
          </button>
          <span v-else class="mono-text muted">--</span>
        </div>
        <div class="meta-chip">
          <span class="meta-chip-label">采样时间</span>
          <span class="mono-text">{{ formatDateTime(timestamp) }}</span>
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
          <div
            class="kpi-tile-value"
            :class="{ 'text-warn': isSlowLatency(httpMetrics.maxLatencyMs) }"
          >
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
          <div class="kpi-tile-sub">
            阈值 ≥ {{ formatInt(httpMetrics.slowRequestThresholdMs ?? 500) }} ms
          </div>
        </div>
      </div>
    </section>

    <!-- 2. JVM 运行态 -->
    <section class="monitor-section">
      <div class="section-header">
        <h4 class="section-title">JVM 运行态</h4>
        <span class="section-badge">
          Uptime：{{ formatUptime(jvmMetrics.uptimeSeconds) }} ·
          {{ jvmMetrics.availableProcessors ?? '--' }} 核
        </span>
      </div>

      <div class="panel-card">
        <div class="progress-block">
          <div class="progress-label-row">
            <span class="progress-name">堆内存使用（Heap）</span>
            <span class="progress-stat mono-text">
              {{ formatDecimal(jvmMetrics.heapUsedMb, 1) }} /
              {{ formatDecimal(jvmMetrics.heapMaxMb, 1) }} MB （{{ heapPercentLabel }}）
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
  </div>
</template>

<script setup>
import { computed } from 'vue'
import {
  calcPercent,
  clampPercent,
  copyTraceId,
  formatDateTime,
  formatDecimal,
  formatInt,
  formatUptime,
  percentColor
} from './monitorUtils'

const props = defineProps({
  traceId: {
    type: String,
    default: ''
  },
  timestamp: {
    type: [String, Number],
    default: ''
  },
  httpMetrics: {
    type: Object,
    default: () => ({})
  },
  jvmMetrics: {
    type: Object,
    default: () => ({})
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const heapPercent = computed(() => {
  const pct = Number(props.jvmMetrics.heapUsagePercent)
  if (Number.isFinite(pct)) return clampPercent(pct)
  return calcPercent(props.jvmMetrics.heapUsedMb, props.jvmMetrics.heapMaxMb)
})

const heapPercentLabel = computed(() => {
  const used = props.jvmMetrics.heapUsedMb
  const pct = props.jvmMetrics.heapUsagePercent
  if (used == null && pct == null) return '--'
  return `${heapPercent.value.toFixed(1)}%`
})

const systemCpuPercent = computed(() => {
  const val = Number(props.jvmMetrics.systemCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? clampPercent(val) : 0
})

const systemCpuLabel = computed(() => {
  const val = Number(props.jvmMetrics.systemCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? `${val.toFixed(1)}%` : '--'
})

const processCpuPercent = computed(() => {
  const val = Number(props.jvmMetrics.processCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? clampPercent(val) : 0
})

const processCpuLabel = computed(() => {
  const val = Number(props.jvmMetrics.processCpuLoadPercent)
  return Number.isFinite(val) && val >= 0 ? `${val.toFixed(1)}%` : '--'
})

function isSlowLatency(ms) {
  const val = Number(ms)
  const threshold = Number(props.httpMetrics.slowRequestThresholdMs) || 500
  return Number.isFinite(val) && val >= threshold
}
</script>

<style scoped>
.monitor-group {
  display: flex;
  flex-direction: column;
  gap: 16px;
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

.cpu-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

@media (max-width: 720px) {
  .kpi-grid-4 {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .cpu-row {
    grid-template-columns: 1fr;
  }
}
</style>
