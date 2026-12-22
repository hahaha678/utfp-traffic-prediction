<template>
  <section :class="['monitor-section', isDark ? 'is-dark' : 'is-light']">
    <div class="section-header">
      <h4 class="section-title">最近慢接口追踪（Slow Requests）</h4>
      <span class="section-badge">
        共 {{ slowRequests.length }} 条 · 阈值 ≥ {{ formatInt(thresholdMs) }} ms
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
        当前暂无超过 {{ formatInt(thresholdMs) }} ms 的慢接口记录，接口响应良好。
      </div>
    </div>
  </section>
</template>

<script setup>
import { copyTraceId, formatDateTime, formatInt } from './monitorUtils'

defineProps({
  slowRequests: {
    type: Array,
    default: () => []
  },
  thresholdMs: {
    type: Number,
    default: 500
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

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
</script>

<style scoped>
.slow-ms {
  font-weight: 700;
}
.time-cell {
  font-size: 11px;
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
</style>
