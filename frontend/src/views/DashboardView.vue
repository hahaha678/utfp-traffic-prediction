<template>
  <div :class="['dashboard-page', isDark ? 'theme-dark' : 'theme-light']">
    <DashboardToolbar
      :is-dark="isDark"
      :sim-running="simStatus.running"
      :mw-status="mwStatus"
      @open-monitor="openMonitorDrawer"
      @toggle-theme="toggleTheme"
    />

    <SimulatorControlBar
      :sim-status="simStatus"
      :sync-version="simSyncVersion"
      :is-dark="isDark"
      @status-change="handleSimStatusChange"
      @refresh-requested="scheduleSilentRefresh"
    />

    <KpiSummaryCards :summary="summary" :is-dark="isDark" />

    <el-row :gutter="16">
      <el-col :xs="24" :lg="14">
        <JinanTrafficMap :stations="stations" :is-dark="isDark" @select-station="selectStation" />
      </el-col>
      <el-col :xs="24" :lg="10">
        <StationTrendPanel :station="selected" :history="selectedHistory" :is-dark="isDark" />
      </el-col>
    </el-row>

    <DistrictRankingPanel
      :district-ranking="districtRanking"
      :stations="stations"
      :is-dark="isDark"
      @select-station="selectStation"
    />

    <SystemMonitorDrawer v-model="monitorDrawerVisible" :is-dark="isDark" />
  </div>
</template>

<script setup>
import { onMounted, onUnmounted, ref, watch } from 'vue'
import http from '../api/http'
import { usePolling } from '../composables/usePolling'
import SystemMonitorDrawer from '../components/SystemMonitorDrawer.vue'
import DashboardToolbar from '../components/dashboard/DashboardToolbar.vue'
import SimulatorControlBar from '../components/dashboard/SimulatorControlBar.vue'
import KpiSummaryCards from '../components/dashboard/KpiSummaryCards.vue'
import JinanTrafficMap from '../components/dashboard/JinanTrafficMap.vue'
import StationTrendPanel from '../components/dashboard/StationTrendPanel.vue'
import DistrictRankingPanel from '../components/dashboard/DistrictRankingPanel.vue'
import { DEFAULT_SIM_STATUS, THEME_KEY } from '../components/dashboard/dashboardHelpers'

const WS_REFRESH_DEBOUNCE_MS = 300

const isDark = ref(localStorage.getItem(THEME_KEY) === 'dark')
const monitorDrawerVisible = ref(false)
const summary = ref({})
const mwStatus = ref(null)
const stations = ref([])
const districtRanking = ref([])
const selected = ref(null)
const selectedHistory = ref([])
const simStatus = ref({ ...DEFAULT_SIM_STATUS })
const simSyncVersion = ref(0)

let refreshTimer = null
let isRefreshing = false
let pendingRefresh = false
let isUnmounted = false
let historyReqSeq = 0

function resolvePollIntervalMs() {
  return Math.max(2000, (Number(simStatus.value.intervalSeconds) || 5) * 1000)
}

const dashboardPolling = usePolling(refreshDashboardSilently, resolvePollIntervalMs, {
  immediate: false,
  pauseWhenHidden: true,
  immediateOnResume: true
})

watch(
  () => [simStatus.value.running, simStatus.value.intervalSeconds],
  ([running]) => {
    if (running) {
      dashboardPolling.restart(resolvePollIntervalMs())
    } else {
      dashboardPolling.stop()
    }
  }
)

function applySimStatus(data, syncControls = false) {
  if (!data || typeof data !== 'object') return
  simStatus.value = { ...simStatus.value, ...data }
  if (syncControls) {
    simSyncVersion.value += 1
  }
}

function handleSimStatusChange({ data, syncControls }) {
  applySimStatus(data, syncControls)
}

function openMonitorDrawer() {
  monitorDrawerVisible.value = true
}

function toggleTheme() {
  isDark.value = !isDark.value
  localStorage.setItem(THEME_KEY, isDark.value ? 'dark' : 'light')
}

function scheduleSilentRefresh() {
  if (isUnmounted) return
  if (refreshTimer) clearTimeout(refreshTimer)
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    refreshDashboardSilently()
  }, WS_REFRESH_DEBOUNCE_MS)
}

function handleWsAlertEvent() {
  scheduleSilentRefresh()
}

async function selectStation(st, { silent = false } = {}) {
  if (!st) return
  selected.value = st
  const reqSeq = ++historyReqSeq
  try {
    const history = await http.get(`/stations/${st.id}/history?limit=96`)
    if (isUnmounted || reqSeq !== historyReqSeq) return
    selectedHistory.value = Array.isArray(history) ? history : []
  } catch {
    if (!silent) {
      // http 拦截器已提示错误
    }
  }
}

async function refreshDashboardSilently() {
  if (isUnmounted) return
  if (isRefreshing) {
    pendingRefresh = true
    return
  }
  isRefreshing = true
  try {
    const [s, ms, dr, mw, sim] = await Promise.all([
      http.get('/dashboard/summary').catch(() => null),
      http.get('/dashboard/map-stations').catch(() => null),
      http.get('/dashboard/district-ranking').catch(() => null),
      http.get('/system/middleware-status', { suppressErrorToast: true }).catch(() => null),
      http.get('/simulator/status').catch(() => null)
    ])
    if (isUnmounted) return

    if (s && typeof s === 'object') summary.value = s
    if (Array.isArray(ms)) stations.value = ms
    if (Array.isArray(dr)) districtRanking.value = dr
    if (mw && typeof mw === 'object') mwStatus.value = mw
    if (sim) applySimStatus(sim, false)

    if (stations.value.length) {
      const currentId = selected.value?.id
      const matched =
        currentId != null ? stations.value.find((item) => item.id === currentId) : null
      const target = matched || stations.value[0]
      if (target) {
        await selectStation(target, { silent: true })
      }
    }
  } finally {
    isRefreshing = false
    if (pendingRefresh && !isUnmounted) {
      pendingRefresh = false
      refreshDashboardSilently()
    }
  }
}

async function loadAll() {
  const [s, ms, dr, mw, sim] = await Promise.all([
    http.get('/dashboard/summary'),
    http.get('/dashboard/map-stations'),
    http.get('/dashboard/district-ranking').catch(() => []),
    http.get('/system/middleware-status').catch(() => null),
    http.get('/simulator/status').catch(() => null)
  ])
  if (isUnmounted) return
  summary.value = s || {}
  stations.value = Array.isArray(ms) ? ms : []
  districtRanking.value = Array.isArray(dr) ? dr : []
  mwStatus.value = mw
  if (sim) applySimStatus(sim, true)
  if (stations.value.length) {
    await selectStation(stations.value[0])
  }
}

onMounted(() => {
  isUnmounted = false
  window.addEventListener('utfp-alert-event', handleWsAlertEvent)
  loadAll()
})

onUnmounted(() => {
  isUnmounted = true
  window.removeEventListener('utfp-alert-event', handleWsAlertEvent)
  dashboardPolling.stop()
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
})
</script>

<style scoped>
.dashboard-page {
  border-radius: 12px;
  padding: 14px;
  transition:
    background-color 0.2s,
    color 0.2s;
}
.theme-light {
  background: transparent;
  color: #0f172a;
}
.theme-dark {
  background: #0b1220;
  color: #e2e8f0;
}
.theme-dark :deep(.el-card) {
  background: #0f172a;
  border-color: #1e293b;
  color: #e2e8f0;
}
.theme-dark :deep(.el-card__header) {
  border-bottom-color: #1e293b;
}
</style>
