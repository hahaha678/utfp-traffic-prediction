<template>
  <div :class="['toolbar', isDark ? 'is-dark' : 'is-light']">
    <div class="toolbar-title">
      <span :class="['pulse-dot', simRunning ? 'is-active' : '']"></span>
      <span>济南路网运行态势实时监测</span>
    </div>
    <div class="toolbar-actions">
      <div
        v-if="mwStatus"
        class="mw-badges is-clickable"
        role="button"
        tabindex="0"
        title="点击打开系统运行态监控抽屉"
        @click="emit('open-monitor')"
        @keydown.enter.prevent="emit('open-monitor')"
        @keydown.space.prevent="emit('open-monitor')"
      >
        <el-tag size="small" type="primary" effect="plain">{{ mwStatus.aiEngine }}</el-tag>
        <el-tag size="small" :type="mwStatus.redisOnline ? 'success' : 'info'" effect="plain">
          缓存：{{ mwStatus.redisOnline ? 'Redis' : 'Caffeine 降级' }}
        </el-tag>
        <el-tag
          size="small"
          :type="mwStatus.circuitBreakers?.pythonPredict === 'CLOSED' ? 'success' : 'warning'"
          effect="plain"
        >
          熔断器：{{ mwStatus.circuitBreakers?.pythonPredict || 'CLOSED' }}
        </el-tag>
        <el-tooltip :content="cacheHitTooltip" placement="bottom">
          <el-tag size="small" :type="cacheHitTagType" effect="plain">
            缓存命中率：{{ cacheHitRateLabel }}
          </el-tag>
        </el-tooltip>
        <el-tooltip placement="bottom">
          <template #content>
            <div v-for="line in threadPoolTooltipLines" :key="line">{{ line }}</div>
          </template>
          <el-tag size="small" :type="threadPoolTagType" effect="plain">
            线程池水位：{{ threadPoolSummaryLabel }}
          </el-tag>
        </el-tooltip>
      </div>
      <el-button
        size="small"
        type="primary"
        class="monitor-trigger-btn"
        @click="emit('open-monitor')"
      >
        📊 运行监控
      </el-button>
      <el-button size="small" class="theme-toggle-btn" @click="emit('toggle-theme')">
        {{ isDark ? '☀ 切换浅色办公' : '🌙 切换深色大屏' }}
      </el-button>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  isDark: {
    type: Boolean,
    default: false
  },
  simRunning: {
    type: Boolean,
    default: false
  },
  mwStatus: {
    type: Object,
    default: null
  }
})

const emit = defineEmits(['open-monitor', 'toggle-theme'])

const cacheHitRateValue = computed(() => {
  const cm = props.mwStatus?.cacheMetrics
  if (!cm || cm.hitRate === null || cm.hitRate === undefined || cm.hitRate === '') return null
  if (typeof cm.hitRate === 'string') {
    const cleaned = cm.hitRate.trim().replace(/%$/, '')
    const parsed = Number(cleaned)
    if (!Number.isFinite(parsed)) return null
    return cm.hitRate.includes('%') ? parsed : parsed <= 1 ? parsed * 100 : parsed
  }
  const raw = Number(cm.hitRate)
  if (!Number.isFinite(raw)) return null
  if (raw === 0) return 0
  if (raw > 1) return raw
  const hits = Number(cm.hits)
  const misses = Number(cm.misses)
  if (Number.isFinite(hits) && Number.isFinite(misses) && hits + misses > 0) {
    const expectedPct = (hits / (hits + misses)) * 100
    return Math.abs(raw - expectedPct) < Math.abs(raw * 100 - expectedPct) ? raw : raw * 100
  }
  return raw * 100
})

const cacheHitRateLabel = computed(() => {
  const val = cacheHitRateValue.value
  return val === null ? '--' : `${val.toFixed(1)}%`
})

const cacheHitTagType = computed(() => {
  const val = cacheHitRateValue.value
  if (val === null) return 'info'
  if (val >= 80) return 'success'
  if (val >= 50) return 'warning'
  return 'info'
})

const cacheHitTooltip = computed(() => {
  const cm = props.mwStatus?.cacheMetrics
  if (!cm || typeof cm !== 'object') return '暂无缓存命中率统计指标'
  const parts = [`命中率 ${cacheHitRateLabel.value}`]
  if (cm.hits != null) parts.push(`命中 ${cm.hits}`)
  if (cm.misses != null) parts.push(`未命中 ${cm.misses}`)
  if (cm.dbLoads != null) parts.push(`回源 ${cm.dbLoads}`)
  if (cm.singleFlightCoalesced != null) parts.push(`SingleFlight合并 ${cm.singleFlightCoalesced}`)
  return parts.join(' · ')
})

const normalizedThreadPools = computed(() => {
  const raw = props.mwStatus?.threadPools
  if (!raw) return []
  const entries = Array.isArray(raw)
    ? raw.map((item, idx) => [item?.name || item?.poolName || `pool-${idx + 1}`, item])
    : typeof raw === 'object'
      ? Object.entries(raw)
      : []
  return entries
    .filter(([, v]) => v && typeof v === 'object')
    .map(([name, info]) => {
      const active = Number(info.activeCount ?? info.active ?? 0) || 0
      const max = Number(info.maxPoolSize ?? info.max ?? info.poolSize ?? 0) || 0
      const queue = Number(info.queueSize ?? info.queued ?? 0) || 0
      const queueCap =
        info.queueCapacity != null
          ? Number(info.queueCapacity)
          : info.queueRemainingCapacity != null
            ? queue + (Number(info.queueRemainingCapacity) || 0)
            : null
      return { name, active, max, queue, queueCap }
    })
})

const threadPoolSummaryLabel = computed(() => {
  const pools = normalizedThreadPools.value
  if (!pools.length) return '--'
  const totalActive = pools.reduce((acc, p) => acc + p.active, 0)
  const totalMax = pools.reduce((acc, p) => acc + p.max, 0)
  const totalQueue = pools.reduce((acc, p) => acc + p.queue, 0)
  return totalMax > 0
    ? `活跃 ${totalActive}/${totalMax} · 队列 ${totalQueue}`
    : `活跃 ${totalActive} · 队列 ${totalQueue}`
})

const threadPoolTagType = computed(() => {
  const pools = normalizedThreadPools.value
  if (!pools.length) return 'info'
  const totalActive = pools.reduce((acc, p) => acc + p.active, 0)
  const totalMax = pools.reduce((acc, p) => acc + p.max, 0)
  const totalQueue = pools.reduce((acc, p) => acc + p.queue, 0)
  const ratio = totalMax > 0 ? totalActive / totalMax : 0
  if (ratio >= 0.8 || totalQueue >= 16) return 'danger'
  if (ratio >= 0.5 || totalQueue > 0) return 'warning'
  return 'success'
})

const threadPoolTooltipLines = computed(() => {
  const pools = normalizedThreadPools.value
  if (!pools.length) return ['暂无受管线程池水位指标']
  return pools.map((p) => {
    const threadPart = p.max > 0 ? `活跃 ${p.active}/${p.max}` : `活跃 ${p.active}`
    const queuePart =
      p.queueCap != null && p.queueCap > 0 ? `队列 ${p.queue}/${p.queueCap}` : `队列 ${p.queue}`
    return `${p.name}：${threadPart}，${queuePart}`
  })
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
  gap: 10px;
  flex-wrap: wrap;
}
.toolbar-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
}
.pulse-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #22c55e;
  box-shadow: 0 0 0 3px rgba(34, 197, 94, 0.22);
}
.pulse-dot.is-active {
  animation: sim-breathe 1.8s ease-in-out infinite;
}
@keyframes sim-breathe {
  0% {
    transform: scale(0.95);
    box-shadow: 0 0 0 0 rgba(34, 197, 94, 0.55);
  }
  65% {
    transform: scale(1.08);
    box-shadow: 0 0 0 6px rgba(34, 197, 94, 0);
  }
  100% {
    transform: scale(0.95);
    box-shadow: 0 0 0 0 rgba(34, 197, 94, 0);
  }
}
.toolbar-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.mw-badges {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.mw-badges.is-clickable {
  cursor: pointer;
  padding: 3px 6px;
  border-radius: 8px;
  border: 1px solid transparent;
  transition:
    background-color 0.18s ease,
    border-color 0.18s ease;
}
.mw-badges.is-clickable:hover {
  background: rgba(37, 99, 235, 0.06);
  border-color: rgba(37, 99, 235, 0.22);
}
.toolbar.is-dark .mw-badges.is-clickable:hover {
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.32);
}
.monitor-trigger-btn {
  font-weight: 600;
}
.toolbar.is-dark :deep(.monitor-trigger-btn) {
  background: linear-gradient(135deg, #0284c7, #2563eb);
  border-color: #38bdf8;
  color: #f8fafc;
}
.toolbar.is-dark :deep(.monitor-trigger-btn:hover) {
  background: linear-gradient(135deg, #0ea5e9, #3b82f6);
  border-color: #7dd3fc;
}
.toolbar.is-dark :deep(.theme-toggle-btn) {
  background-color: #1e293b;
  border-color: #334155;
  color: #e2e8f0;
}
.toolbar.is-dark :deep(.theme-toggle-btn:hover) {
  background-color: #273549;
  border-color: #38bdf8;
  color: #f8fafc;
}
</style>
