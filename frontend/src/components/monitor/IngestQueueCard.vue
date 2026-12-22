<template>
  <section :class="['monitor-section', isDark ? 'is-dark' : 'is-light']">
    <div class="section-header">
      <h4 class="section-title">异步上报削峰队列（Traffic Ingest）</h4>
      <span class="section-badge mono-text">
        可用许可 {{ formatInt(ingest.availablePermits) }}
      </span>
    </div>

    <div class="panel-card">
      <div class="progress-block">
        <div class="progress-label-row">
          <span class="progress-name">待刷盘队列水位</span>
          <span class="progress-stat mono-text">
            {{ formatInt(ingest.queueSize) }} / {{ formatInt(ingest.queueCapacity) }} （{{
              ingestUsagePercent.toFixed(1)
            }}%）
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
          <strong class="mono-text">{{ formatInt(ingest.acceptedCount) }}</strong>
        </div>
        <div class="mini-stat">
          <span class="mini-stat-label">批量落库 (Flushed)</span>
          <strong class="mono-text text-success">{{ formatInt(ingest.flushedCount) }}</strong>
        </div>
        <div class="mini-stat">
          <span class="mini-stat-label">刷盘批次 (Batches)</span>
          <strong class="mono-text">{{ formatInt(ingest.batchFlushes) }}</strong>
        </div>
        <div class="mini-stat">
          <span class="mini-stat-label">幂等去重 (Dedup)</span>
          <strong class="mono-text">{{ formatInt(ingest.deduplicatedCount) }}</strong>
        </div>
        <div class="mini-stat">
          <span class="mini-stat-label">落库失败 (Failed)</span>
          <strong class="mono-text" :class="{ 'text-danger': Number(ingest.failedCount) > 0 }">
            {{ formatInt(ingest.failedCount) }}
          </strong>
        </div>
        <div class="mini-stat">
          <span class="mini-stat-label">满载拒收 (Rejected)</span>
          <strong class="mono-text" :class="{ 'text-danger': Number(ingest.rejectedCount) > 0 }">
            {{ formatInt(ingest.rejectedCount) }}
          </strong>
        </div>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import { calcPercent, formatInt, percentColor } from './monitorUtils'

const props = defineProps({
  ingest: {
    type: Object,
    default: () => ({})
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const ingestUsagePercent = computed(() =>
  calcPercent(props.ingest.queueSize, props.ingest.queueCapacity)
)
</script>
