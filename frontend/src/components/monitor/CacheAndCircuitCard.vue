<template>
  <section :class="['monitor-section', isDark ? 'is-dark' : 'is-light']">
    <div class="section-header">
      <h4 class="section-title">缓存与中间件状态</h4>
      <div class="inline-tags">
        <el-tag size="small" :type="middleware.redisOnline ? 'success' : 'info'" effect="plain">
          {{ middleware.redisOnline ? 'Redis 在线' : 'Caffeine 本地降级' }}
        </el-tag>
        <el-tag size="small" :type="middleware.aiConfigured ? 'primary' : 'warning'" effect="plain">
          {{ middleware.aiConfigured ? 'AI 已配置' : '规则兜底' }}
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
          <strong class="mono-text text-primary">
            {{ formatInt(cacheMetrics.singleFlightCoalesced) }}
          </strong>
        </div>
      </div>

      <div class="mw-detail-grid">
        <div class="mw-detail-item">
          <span class="mw-detail-label">缓存模式</span>
          <span class="mono-text">{{ middleware.cacheMode || '--' }}</span>
        </div>
        <div class="mw-detail-item">
          <span class="mw-detail-label">事件总线</span>
          <span class="mono-text">
            {{ middleware.eventBusMode || '--' }}
            （已发布 {{ formatInt(middleware.eventsPublished) }}）
          </span>
        </div>
        <div class="mw-detail-item">
          <span class="mw-detail-label">AI 引擎</span>
          <span class="mono-text">{{ middleware.aiEngine || '--' }}</span>
        </div>
        <div class="mw-detail-item">
          <span class="mw-detail-label">DeepSeek 限流余量</span>
          <span class="mono-text">{{ middleware.deepseekRateLimitAvailable ?? '--' }}</span>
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
</template>

<script setup>
import { computed } from 'vue'
import { clampPercent, formatInt } from './monitorUtils'

const CB_LABELS = {
  pythonPredict: 'Python 预测服务',
  deepseekAi: 'DeepSeek AI 服务'
}

const props = defineProps({
  middleware: {
    type: Object,
    default: () => ({})
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const cacheMetrics = computed(() => props.middleware?.cacheMetrics || {})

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
      return clampPercent(
        Math.abs(num - expected) < Math.abs(num * 100 - expected) ? num : num * 100
      )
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
  const raw = props.middleware.circuitBreakers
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
</script>

<style scoped>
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

@media (max-width: 720px) {
  .mw-detail-grid {
    grid-template-columns: 1fr;
  }
}
</style>
