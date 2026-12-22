<template>
  <el-row :gutter="14" :class="['mb', 'kpi-summary-row', isDark ? 'is-dark' : 'is-light']">
    <el-col :xs="12" :md="6">
      <el-card shadow="never" class="themed-card kpi-card">
        <div class="kpi-label">近 24h 累计车流量</div>
        <div class="kpi-val">{{ (summary.totalFlow || 0).toLocaleString() }}</div>
      </el-card>
    </el-col>
    <el-col :xs="12" :md="6">
      <el-card shadow="never" class="themed-card kpi-card">
        <div class="kpi-label">路网平均车速</div>
        <div class="kpi-val">{{ summary.avgSpeed || 0 }} <small>km/h</small></div>
      </el-card>
    </el-col>
    <el-col :xs="12" :md="6">
      <el-card shadow="never" class="themed-card kpi-card">
        <div class="kpi-label">当前拥堵卡口</div>
        <div class="kpi-val danger">
          {{ summary.congestedStations || 0 }} / {{ summary.totalStations || 0 }}
        </div>
      </el-card>
    </el-col>
    <el-col :xs="12" :md="6">
      <el-card shadow="never" class="themed-card kpi-card">
        <div class="kpi-label">待处理拥堵预警</div>
        <div class="kpi-val danger">{{ summary.pendingAlerts || 0 }}</div>
      </el-card>
    </el-col>
  </el-row>
</template>

<script setup>
defineProps({
  summary: {
    type: Object,
    default: () => ({})
  },
  isDark: {
    type: Boolean,
    default: false
  }
})
</script>

<style scoped>
.mb {
  margin-bottom: 14px;
}
.themed-card {
  transition:
    background-color 0.2s,
    border-color 0.2s,
    color 0.2s;
}
.kpi-summary-row.is-dark :deep(.el-card) {
  background: #0f172a;
  border-color: #1e293b;
  color: #e2e8f0;
}
.kpi-label {
  font-size: 12px;
  color: #64748b;
}
.kpi-summary-row.is-dark .kpi-label {
  color: #94a3b8;
}
.kpi-val {
  font-size: 24px;
  font-weight: 700;
  margin-top: 6px;
}
.kpi-summary-row.is-dark .kpi-val {
  color: #38bdf8;
}
.kpi-val.danger {
  color: #dc2626;
}
.kpi-summary-row.is-dark .kpi-val.danger {
  color: #f87171;
}
</style>
