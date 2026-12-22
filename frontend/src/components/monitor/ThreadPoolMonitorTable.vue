<template>
  <section :class="['monitor-section', isDark ? 'is-dark' : 'is-light']">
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
            <span class="progress-stat mono-text">
              {{ pool.queueSize }} / {{ pool.queueCapacity }}
            </span>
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
</template>

<script setup>
import { computed } from 'vue'
import { calcPercent, formatInt, percentColor, toSafeNumber } from './monitorUtils'

const POOL_LABELS = {
  aiSseExecutor: 'AI SSE 流式推理池',
  ingestConsumerExecutor: '交通数据削峰落库池',
  asyncAuditExecutor: '异步安全审计池',
  alertEventExecutor: '预警事件分发池',
  trafficIngestExecutor: '交通数据削峰落库池',
  auditLogExecutor: '异步安全审计池'
}

const props = defineProps({
  threadPools: {
    type: Object,
    default: () => ({})
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const threadPoolList = computed(() => {
  const raw = props.threadPools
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

function poolStatusType(pool) {
  const activePct = calcPercent(pool.active, pool.maxPoolSize)
  const queuePct = calcPercent(pool.queueSize, pool.queueCapacity)
  if (activePct >= 85 || queuePct >= 80) return 'danger'
  if (activePct >= 60 || queuePct > 0) return 'warning'
  return 'success'
}
</script>

<style scoped>
.pool-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.panel-card.pool-card {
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

@media (max-width: 720px) {
  .pool-grid {
    grid-template-columns: 1fr;
  }
}
</style>
