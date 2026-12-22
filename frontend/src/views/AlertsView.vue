<template>
  <el-row :gutter="16">
    <el-col :xs="24" :lg="10">
      <el-card shadow="never">
        <template #header>
          <div class="between">
            <strong>拥堵预警工单列表</strong>
            <div class="header-actions">
              <el-radio-group v-model="statusFilter" size="small" @change="onStatusFilterChange">
                <el-radio-button :value="null">全部</el-radio-button>
                <el-radio-button :value="0">待处理</el-radio-button>
                <el-radio-button :value="1">已处理</el-radio-button>
              </el-radio-group>
              <el-button size="small" :loading="exportingAlerts" @click="exportAlertsReport">
                导出预警报表
              </el-button>
            </div>
          </div>
        </template>
        <div v-if="alerts.length" class="alert-list">
          <div
            v-for="a in alerts"
            :key="a.id"
            :class="['alert-card', selected?.id === a.id ? 'active' : '']"
            @click="selectAlert(a)"
          >
            <div class="between">
              <div class="card-title">
                <strong>{{ a.stationName }}</strong>
                <span v-if="a.district" class="district-badge">{{ a.district }}</span>
              </div>
              <el-tag size="small" :type="a.status === 0 ? 'danger' : 'success'">
                {{ a.status === 0 ? '待处理' : '已处理' }}
              </el-tag>
            </div>
            <p class="msg">{{ a.message }}</p>
            <div class="sub between">
              <span>{{ a.alertType === 'PREDICTED' ? '预测前瞻预警' : '实时拥堵预警' }} · {{ formatDateTime(a.createdAt) }}</span>
              <span v-if="a.status === 1 && a.handlerName" class="handler-mini">
                处置：{{ a.handlerName }}
              </span>
            </div>
          </div>
        </div>
        <el-empty v-else description="当前筛选条件下暂无预警工单" />
        <div v-if="total > 0" class="pager-wrap">
          <el-pagination
            v-model:current-page="page"
            :page-size="pageSize"
            :total="total"
            size="small"
            background
            layout="total, prev, pager, next"
            @current-change="loadAlerts"
          />
        </div>
      </el-card>
    </el-col>

    <el-col :xs="24" :lg="14">
      <AlertAiPanel
        :alert="selected"
        @handled="loadAlerts"
        @conflict="onHandleConflict"
        @advice-generated="onAdviceGenerated"
      />
    </el-col>
  </el-row>
</template>

<script setup>
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { formatDateTime } from '../utils/metrics'
import AlertAiPanel from '../components/alerts/AlertAiPanel.vue'

const route = useRoute()

const alerts = ref([])
const statusFilter = ref(null)
const page = ref(1)
const pageSize = ref(10)
const total = ref(0)
const selected = ref(null)
const exportingAlerts = ref(false)

function onStatusFilterChange() {
  page.value = 1
  loadAlerts()
}

async function exportAlertsReport() {
  exportingAlerts.value = true
  try {
    const token = localStorage.getItem('utfp_token') || ''
    const query = statusFilter.value !== null ? `?status=${encodeURIComponent(statusFilter.value)}` : ''
    const resp = await fetch(`/api/v1/reports/alerts-export${query}`, {
      headers: { Authorization: `Bearer ${token}` }
    })
    if (!resp.ok) {
      throw new Error(`预警报表导出失败 (${resp.status})`)
    }
    const blob = await resp.blob()
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'alerts_report.csv'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('预警统计报表导出成功')
  } catch (e) {
    ElMessage.error(e.message || '预警统计报表导出失败')
  } finally {
    exportingAlerts.value = false
  }
}

function pickInitialAlert(list) {
  if (!list.length) return null
  const queryStationId = route.query.stationId ? Number(route.query.stationId) : null
  if (queryStationId) {
    const pendingMatch = list.find((a) => Number(a.stationId) === queryStationId && a.status === 0)
    if (pendingMatch) return pendingMatch
    const anyMatch = list.find((a) => Number(a.stationId) === queryStationId)
    if (anyMatch) return anyMatch
  }
  if (selected.value) {
    const existing = list.find((a) => a.id === selected.value.id)
    if (existing) return existing
  }
  return list[0]
}

async function loadAlerts() {
  const params = {
    page: page.value,
    size: pageSize.value
  }
  if (statusFilter.value !== null) {
    params.status = statusFilter.value
  }
  const data = await http.get('/alerts', { params })
  if (Array.isArray(data)) {
    alerts.value = data
    total.value = data.length
  } else {
    alerts.value = Array.isArray(data?.records) ? data.records : []
    total.value = Number(data?.total ?? alerts.value.length)
  }
  selected.value = pickInitialAlert(alerts.value)
}

function selectAlert(a) {
  selected.value = a
}

function onHandleConflict() {
  loadAlerts().catch(() => {})
}

function onAdviceGenerated({ alertId, aiAdvice }) {
  const item = alerts.value.find((a) => a.id === alertId)
  if (item) item.aiAdvice = aiAdvice
  if (selected.value?.id === alertId) {
    selected.value.aiAdvice = aiAdvice
  }
}

watch(
  () => route.query.stationId,
  (val) => {
    if (!val || !alerts.value.length) return
    const stationId = Number(val)
    const match =
      alerts.value.find((a) => Number(a.stationId) === stationId && a.status === 0) ||
      alerts.value.find((a) => Number(a.stationId) === stationId)
    if (match) selectAlert(match)
  }
)

function onWsAlertEvent() {
  loadAlerts()
}

onMounted(() => {
  loadAlerts()
  window.addEventListener('utfp-alert-event', onWsAlertEvent)
})

onUnmounted(() => {
  window.removeEventListener('utfp-alert-event', onWsAlertEvent)
})
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.header-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.card-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.district-badge {
  font-size: 11px;
  color: #475569;
  background: #f1f5f9;
  padding: 1px 6px;
  border-radius: 4px;
}
.alert-list { display: flex; flex-direction: column; gap: 10px; max-height: 620px; overflow-y: auto; }
.alert-card {
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}
.alert-card:hover { border-color: #93c5fd; }
.alert-card.active { border-color: #2563eb; background: #eff6ff; }
.msg { margin: 6px 0; font-size: 13px; color: #334155; }
.sub { font-size: 12px; color: #64748b; }
.handler-mini { color: #059669; font-weight: 500; }
.pager-wrap { margin-top: 12px; display: flex; justify-content: flex-end; }
</style>
