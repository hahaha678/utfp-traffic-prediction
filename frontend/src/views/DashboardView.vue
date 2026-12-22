<template>
  <div :class="['dashboard-page', isDark ? 'theme-dark' : 'theme-light']">
    <div class="toolbar">
      <div class="toolbar-title">
        <span :class="['pulse-dot', simStatus.running ? 'is-active' : '']"></span>
        <span>济南路网运行态势实时监测</span>
      </div>
      <div class="toolbar-actions">
        <div
          v-if="mwStatus"
          class="mw-badges is-clickable"
          role="button"
          tabindex="0"
          title="点击打开系统运行态监控抽屉"
          @click="openMonitorDrawer"
          @keydown.enter.prevent="openMonitorDrawer"
          @keydown.space.prevent="openMonitorDrawer"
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
          @click="openMonitorDrawer"
        >
          📊 运行监控
        </el-button>
        <el-button size="small" class="theme-toggle-btn" @click="toggleTheme">
          {{ isDark ? '☀ 切换浅色办公' : '🌙 切换深色大屏' }}
        </el-button>
      </div>
    </div>

    <div class="sim-bar">
      <div class="sim-bar-left">
        <el-tooltip :content="simStatusTooltip" placement="bottom">
          <span :class="['sim-status-pill', simStatus.running ? 'is-running' : 'is-stopped']">
            <i :class="['sim-status-dot', simStatus.running ? 'breathing' : '']"></i>
            <span v-if="simStatus.running">
              实时采集中 · 虚拟时刻 {{ virtualTimeHm }} · 第 {{ simStatus.ticksExecuted }} 轮
            </span>
            <span v-else>静态快照模式</span>
          </span>
        </el-tooltip>
        <span v-if="canResetSim" class="sim-tracked-meta">
          模拟累计：<b>{{ simStatus.trackedSimulatedRecords }}</b> 条记录 /
          <b>{{ simStatus.trackedSimulatedAlerts }}</b> 条预警
        </span>
      </div>

      <div class="sim-bar-controls">
        <div class="sim-control-item">
          <span class="sim-control-label">采集间隔</span>
          <el-select
            v-model="simInterval"
            size="small"
            class="sim-interval-select"
            :disabled="simToggleLoading || simResetLoading"
            @change="onIntervalChange"
          >
            <el-option
              v-for="opt in intervalOptions"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </div>

        <label class="sim-control-item sim-switch-item">
          <span class="sim-control-label">超阈触发预警</span>
          <el-switch
            v-model="simGenerateAlerts"
            size="small"
            :disabled="simToggleLoading || simResetLoading"
            @change="onGenerateAlertsChange"
          />
        </label>

        <div class="sim-btn-group">
          <el-button
            size="small"
            :type="simStatus.running ? 'warning' : 'primary'"
            :loading="simToggleLoading"
            :disabled="simStepLoading || simResetLoading"
            @click="toggleSimulator"
          >
            {{ simStatus.running ? '暂停实时采集' : '启动实时采集' }}
          </el-button>
          <el-button
            size="small"
            class="sim-step-btn"
            :loading="simStepLoading"
            :disabled="simToggleLoading || simResetLoading"
            @click="stepSimulator"
          >
            步进 +15min
          </el-button>
          <el-button
            size="small"
            type="danger"
            plain
            class="sim-reset-btn"
            :loading="simResetLoading"
            :disabled="!canResetSim || simToggleLoading || simStepLoading"
            @click="resetSimulator"
          >
            清理模拟数据
          </el-button>
        </div>
      </div>
    </div>

    <el-row :gutter="14" class="mb">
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
          <div class="kpi-val danger">{{ summary.congestedStations || 0 }} / {{ summary.totalStations || 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :md="6">
        <el-card shadow="never" class="themed-card kpi-card">
          <div class="kpi-label">待处理拥堵预警</div>
          <div class="kpi-val danger">{{ summary.pendingAlerts || 0 }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16">
      <el-col :xs="24" :lg="14">
        <el-card shadow="never" class="themed-card">
          <template #header>
            <div class="between">
              <strong class="card-heading">济南主城区卡口交通态势地图（ECharts + GeoJSON）</strong>
              <div class="geo-legend">
                <span class="legend-item"><i class="dot smooth"></i>畅通</span>
                <span class="legend-item"><i class="dot slow"></i>缓行</span>
                <span class="legend-item"><i class="dot jam"></i>拥堵</span>
              </div>
            </div>
          </template>
          <div ref="mapRef" style="height: 500px; width: 100%"></div>
        </el-card>
      </el-col>
      <el-col :xs="24" :lg="10">
        <el-card shadow="never" class="themed-card">
          <template #header>
            <div class="between">
              <strong class="card-heading">{{ selected?.stationName || '请选择卡口' }} — 24h 流量与车速</strong>
              <el-tag v-if="selected" :type="levelType(selected.congestionLevel)">
                {{ levelText(selected.congestionLevel) }}
              </el-tag>
            </div>
          </template>
          <div v-if="selected" class="meta">
            <span>行政区：<b>{{ selected.district }}</b></span>
            <span>实时流量：<b>{{ selected.flowCount }}</b> 辆/h</span>
            <span>车速：<b>{{ selected.avgSpeed }}</b> km/h</span>
            <span>阈值：<b>{{ selected.flowThreshold }}</b> 辆/h</span>
          </div>
          <div v-if="selected" class="quick-jumps">
            <el-button type="primary" size="default" class="jump-btn" @click="goPredict">
              去短时预测
            </el-button>
            <el-button type="warning" size="default" plain class="jump-btn" @click="goAlerts">
              去 AI 预警处置
            </el-button>
          </div>
          <div ref="lineRef" style="height: 390px; width: 100%"></div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="themed-card ranking-card">
      <template #header>
        <div class="between">
          <strong class="card-heading">济南各行政区拥堵排名（按平均负载率）</strong>
          <span class="rank-hint">点击柱条联动查看该区最拥堵卡口</span>
        </div>
      </template>
      <div ref="rankRef" style="height: 260px; width: 100%"></div>
    </el-card>

    <SystemMonitorDrawer v-model="monitorDrawerVisible" :is-dark="isDark" />
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import * as echarts from 'echarts'
import jinanGeo from '../assets/geo/jinan.json'
import http from '../api/http'
import SystemMonitorDrawer from '../components/SystemMonitorDrawer.vue'

echarts.registerMap('jinan', jinanGeo)

const THEME_KEY = 'utfp_dashboard_theme'
const WS_REFRESH_DEBOUNCE_MS = 300
const router = useRouter()

const isDark = ref(localStorage.getItem(THEME_KEY) === 'dark')
const monitorDrawerVisible = ref(false)
const summary = ref({})
const mwStatus = ref(null)
const stations = ref([])
const districtRanking = ref([])
const selected = ref(null)
const selectedHistory = ref([])
const mapRef = ref(null)
const lineRef = ref(null)
const rankRef = ref(null)
let mapChart = null
let lineChart = null
let rankChart = null
let mapInitialized = false
let lineInitialized = false
let rankInitialized = false

const simStatus = ref({
  running: false,
  intervalSeconds: 5,
  generateAlerts: true,
  ticksExecuted: 0,
  maxTicks: 200,
  totalRecordsInserted: 0,
  totalAlertsCreated: 0,
  trackedSimulatedRecords: 0,
  trackedSimulatedAlerts: 0,
  lastVirtualTime: null,
  lastTickAt: null
})
const simInterval = ref(5)
const simGenerateAlerts = ref(true)
const simToggleLoading = ref(false)
const simStepLoading = ref(false)
const simResetLoading = ref(false)

let refreshTimer = null
let isRefreshing = false
let pendingRefresh = false
let isUnmounted = false
let historyReqSeq = 0

const levelText = (l) => (l === 2 ? '拥堵' : l === 1 ? '缓行' : '畅通')
const levelType = (l) => (l === 2 ? 'danger' : l === 1 ? 'warning' : 'success')
const levelColor = (l) => (l === 2 ? '#ef4444' : l === 1 ? '#f59e0b' : '#22c55e')
const loadRatioColor = (ratio) => {
  const val = Number(ratio) || 0
  if (val >= 100) return '#ef4444'
  if (val >= 80) return '#f59e0b'
  return '#22c55e'
}

function formatVirtualHm(val) {
  if (!val) return '--:--'
  const str = String(val).replace('T', ' ')
  const match = str.match(/\b(\d{2}:\d{2})(?::\d{2})?/)
  if (match) return match[1]
  return str.length >= 16 ? str.slice(11, 16) : '--:--'
}

const virtualTimeHm = computed(() => formatVirtualHm(simStatus.value.lastVirtualTime))

const cacheHitRateValue = computed(() => {
  const cm = mwStatus.value?.cacheMetrics
  if (!cm || cm.hitRate === null || cm.hitRate === undefined || cm.hitRate === '') return null
  if (typeof cm.hitRate === 'string') {
    const cleaned = cm.hitRate.trim().replace(/%$/, '')
    const parsed = Number(cleaned)
    if (!Number.isFinite(parsed)) return null
    return cm.hitRate.includes('%') ? parsed : (parsed <= 1 ? parsed * 100 : parsed)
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
  const cm = mwStatus.value?.cacheMetrics
  if (!cm || typeof cm !== 'object') return '暂无缓存命中率统计指标'
  const parts = [`命中率 ${cacheHitRateLabel.value}`]
  if (cm.hits != null) parts.push(`命中 ${cm.hits}`)
  if (cm.misses != null) parts.push(`未命中 ${cm.misses}`)
  if (cm.dbLoads != null) parts.push(`回源 ${cm.dbLoads}`)
  if (cm.singleFlightCoalesced != null) parts.push(`SingleFlight合并 ${cm.singleFlightCoalesced}`)
  return parts.join(' · ')
})

const normalizedThreadPools = computed(() => {
  const raw = mwStatus.value?.threadPools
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
    const queuePart = p.queueCap != null && p.queueCap > 0 ? `队列 ${p.queue}/${p.queueCap}` : `队列 ${p.queue}`
    return `${p.name}：${threadPart}，${queuePart}`
  })
})

const canResetSim = computed(
  () =>
    (Number(simStatus.value.trackedSimulatedRecords) || 0) > 0 ||
    (Number(simStatus.value.trackedSimulatedAlerts) || 0) > 0
)

const intervalOptions = computed(() => {
  const presets = [3, 5, 10]
  const current = Number(simInterval.value)
  if (Number.isFinite(current) && current >= 2 && current <= 60 && !presets.includes(current)) {
    presets.push(current)
    presets.sort((a, b) => a - b)
  }
  return presets.map((sec) => ({ label: `${sec} 秒`, value: sec }))
})

const simStatusTooltip = computed(() => {
  const s = simStatus.value
  const vTime = s.lastVirtualTime ? String(s.lastVirtualTime).replace('T', ' ').slice(0, 19) : '未推进'
  if (s.running) {
    return `实时采集引擎运行中（每 ${s.intervalSeconds} 秒推进 +15min，已执行 ${s.ticksExecuted}/${s.maxTicks} 轮，最新虚拟时刻 ${vTime}）`
  }
  return `当前为静态快照模式（最新虚拟时刻 ${vTime}，已追踪模拟记录 ${s.trackedSimulatedRecords || 0} 条、模拟预警 ${s.trackedSimulatedAlerts || 0} 条）`
})

function applySimStatus(data, syncControls = false) {
  if (!data || typeof data !== 'object') return
  simStatus.value = {
    ...simStatus.value,
    ...data
  }
  if (syncControls || data.running) {
    const nextInterval = Number(data.intervalSeconds)
    if (Number.isFinite(nextInterval) && nextInterval >= 2 && nextInterval <= 60) {
      simInterval.value = nextInterval
    }
    if (typeof data.generateAlerts === 'boolean') {
      simGenerateAlerts.value = data.generateAlerts
    }
  }
}

async function toggleSimulator() {
  simToggleLoading.value = true
  try {
    if (simStatus.value.running) {
      const data = await http.post('/simulator/stop')
      applySimStatus(data, false)
      ElMessage.info('已暂停实时模拟采集')
    } else {
      const data = await http.post('/simulator/start', {
        intervalSeconds: simInterval.value,
        generateAlerts: simGenerateAlerts.value
      })
      applySimStatus(data, true)
      ElMessage.success(`已启动实时模拟采集（每 ${simStatus.value.intervalSeconds} 秒推进 +15min）`)
    }
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simToggleLoading.value = false
  }
}

async function onIntervalChange(val) {
  if (!simStatus.value.running) return
  const prev = simStatus.value.intervalSeconds
  simToggleLoading.value = true
  try {
    const data = await http.post('/simulator/start', {
      intervalSeconds: val,
      generateAlerts: simGenerateAlerts.value
    })
    applySimStatus(data, true)
    ElMessage.success(`采集间隔已实时生效：每 ${simStatus.value.intervalSeconds} 秒`)
  } catch {
    simInterval.value = prev
  } finally {
    simToggleLoading.value = false
  }
}

async function onGenerateAlertsChange(val) {
  if (!simStatus.value.running) return
  const prev = simStatus.value.generateAlerts
  simToggleLoading.value = true
  try {
    const data = await http.post('/simulator/start', {
      intervalSeconds: simInterval.value,
      generateAlerts: val
    })
    applySimStatus(data, true)
    ElMessage.success(val ? '已开启超阈自动触发预警' : '已关闭超阈自动触发预警')
  } catch {
    simGenerateAlerts.value = prev
  } finally {
    simToggleLoading.value = false
  }
}

async function stepSimulator() {
  simStepLoading.value = true
  try {
    const res = await http.post('/simulator/step', {
      generateAlerts: simGenerateAlerts.value
    })
    if (res?.status) {
      applySimStatus(res.status, false)
    }
    const hm = formatVirtualHm(res?.virtualTime || simStatus.value.lastVirtualTime)
    const recCount = Number(res?.recordsInserted) || 0
    const alertCount = Number(res?.alertsCreated) || 0
    const alertPart = alertCount > 0 ? `，触发 ${alertCount} 条预警` : ''
    ElMessage.success(`单步推进至 ${hm}：新增 ${recCount} 条监测数据${alertPart}`)
    scheduleSilentRefresh()
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simStepLoading.value = false
  }
}

async function resetSimulator() {
  if (!canResetSim.value) return
  const rec = Number(simStatus.value.trackedSimulatedRecords) || 0
  const alerts = Number(simStatus.value.trackedSimulatedAlerts) || 0
  try {
    await ElMessageBox.confirm(
      `确认清理模拟产生的 ${rec} 条流量记录与 ${alerts} 条拥堵预警吗？清理后大屏将恢复到初始快照状态。`,
      '清理模拟数据',
      {
        confirmButtonText: '确认清理',
        cancelButtonText: '取消',
        type: 'warning'
      }
    )
  } catch {
    return
  }

  simResetLoading.value = true
  try {
    const res = await http.post('/simulator/reset')
    if (res?.status) {
      applySimStatus(res.status, false)
    }
    const deletedRecords = Number(res?.deletedRecords) || 0
    const deletedAlerts = Number(res?.deletedAlerts) || 0
    ElMessage.success(`清理完成：已移除 ${deletedRecords} 条模拟记录、${deletedAlerts} 条模拟预警`)
    scheduleSilentRefresh()
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simResetLoading.value = false
  }
}

function openMonitorDrawer() {
  monitorDrawerVisible.value = true
}

function toggleTheme() {
  isDark.value = !isDark.value
  localStorage.setItem(THEME_KEY, isDark.value ? 'dark' : 'light')
  renderMap(true)
  renderDistrictRanking(true)
  if (selected.value) {
    renderLineChart(selected.value, selectedHistory.value, true)
  }
}

function goPredict() {
  if (!selected.value) return
  router.push({ path: '/predict', query: { stationId: selected.value.id } })
}

function goAlerts() {
  if (!selected.value) return
  router.push({ path: '/alerts', query: { stationId: selected.value.id } })
}

function handleResize() {
  mapChart?.resize()
  lineChart?.resize()
  rankChart?.resize()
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

    renderMap(false)
    renderDistrictRanking(false)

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
  renderMap(true)
  renderDistrictRanking(true)
  if (stations.value.length) {
    await selectStation(stations.value[0])
  }
}

function renderMap(fullRedraw = false) {
  if (!mapRef.value) return
  if (!mapChart) {
    mapChart = echarts.init(mapRef.value)
    mapChart.on('click', (params) => {
      if (params.data?.station) selectStation(params.data.station)
    })
  }
  const dark = isDark.value
  const pts = stations.value.map((s) => ({
    name: s.stationName,
    value: [Number(s.longitude), Number(s.latitude), s.flowCount],
    station: s,
    itemStyle: { color: levelColor(s.congestionLevel) }
  }))

  if (mapInitialized && !fullRedraw) {
    mapChart.setOption(
      {
        series: [
          {
            name: '监测卡口',
            data: pts
          }
        ]
      },
      false
    )
    return
  }

  mapChart.setOption(
    {
      backgroundColor: dark ? '#0f172a' : 'transparent',
      tooltip: {
        trigger: 'item',
        backgroundColor: dark ? 'rgba(15, 23, 42, 0.94)' : 'rgba(255, 255, 255, 0.96)',
        borderColor: dark ? '#334155' : '#e2e8f0',
        textStyle: { color: dark ? '#f1f5f9' : '#0f172a' },
        formatter: (p) => {
          const s = p.data?.station
          if (!s) return p.name
          return `<b>${s.stationName}</b><br/>行政区：${s.district}<br/>流量：${s.flowCount} 辆/h<br/>车速：${s.avgSpeed} km/h<br/>状态：${levelText(s.congestionLevel)}`
        }
      },
      geo: {
        map: 'jinan',
        roam: true,
        zoom: 1.24,
        layoutCenter: ['50%', '50%'],
        layoutSize: '108%',
        label: { show: true, color: dark ? '#94a3b8' : '#475569', fontSize: 12 },
        itemStyle: {
          areaColor: dark ? '#1e293b' : '#eff6ff',
          borderColor: dark ? '#38bdf8' : '#93c5fd',
          borderWidth: dark ? 1.4 : 1.4
        },
        emphasis: {
          label: { color: dark ? '#f8fafc' : '#0f172a' },
          itemStyle: { areaColor: dark ? '#273549' : '#dbeafe' }
        }
      },
      series: [
        {
          name: '监测卡口',
          type: 'effectScatter',
          coordinateSystem: 'geo',
          data: pts,
          symbolSize: (val) => Math.max(16, Math.min(28, val[2] / 58)),
          rippleEffect: { brushType: 'stroke', scale: 2.8 },
          label: {
            show: true,
            position: 'right',
            distance: 6,
            formatter: '{b}',
            fontSize: 12,
            fontWeight: 500,
            color: dark ? '#e2e8f0' : '#0f172a'
          }
        }
      ]
    },
    true
  )
  mapInitialized = true
}

function pickMostCongestedStation(district) {
  const candidates = stations.value.filter((s) => s.district === district)
  if (!candidates.length) return null
  const calcLoad = (s) => {
    const threshold = Number(s.flowThreshold)
    const flow = Number(s.flowCount) || 0
    return threshold > 0 ? flow / threshold : 0
  }
  return [...candidates].sort((a, b) => {
    const levelDiff = (Number(b.congestionLevel) || 0) - (Number(a.congestionLevel) || 0)
    if (levelDiff !== 0) return levelDiff
    const loadDiff = calcLoad(b) - calcLoad(a)
    if (Math.abs(loadDiff) > 1e-9) return loadDiff > 0 ? 1 : -1
    return (Number(b.flowCount) || 0) - (Number(a.flowCount) || 0)
  })[0]
}

function renderDistrictRanking(fullRedraw = false) {
  if (!rankRef.value) return
  if (!rankChart) {
    rankChart = echarts.init(rankRef.value)
    rankChart.on('click', (params) => {
      const district = params.data?.districtItem?.district || params.name
      if (!district) return
      const bestStation = pickMostCongestedStation(district)
      if (bestStation) {
        selectStation(bestStation)
      }
    })
  }
  const dark = isDark.value
  const textColor = dark ? '#cbd5e1' : '#475569'
  const splitLineColor = dark ? 'rgba(148, 163, 184, 0.16)' : '#e2e8f0'
  const axisLineColor = dark ? '#334155' : '#cbd5e1'
  const rows = districtRanking.value || []
  const yData = rows.map((r) => r.district)
  const barData = rows.map((r) => ({
    value: Number(r.loadRatio) || 0,
    districtItem: r,
    itemStyle: {
      color: loadRatioColor(r.loadRatio),
      borderRadius: [0, 4, 4, 0]
    }
  }))

  if (rankInitialized && !fullRedraw) {
    rankChart.setOption(
      {
        yAxis: { data: yData },
        series: [
          {
            name: '平均负载率',
            data: barData
          }
        ]
      },
      false
    )
    return
  }

  rankChart.setOption(
    {
      backgroundColor: dark ? '#0f172a' : 'transparent',
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow' },
        backgroundColor: dark ? 'rgba(15, 23, 42, 0.94)' : 'rgba(255, 255, 255, 0.96)',
        borderColor: dark ? '#334155' : '#e2e8f0',
        textStyle: { color: dark ? '#f1f5f9' : '#0f172a' },
        formatter: (params) => {
          const first = Array.isArray(params) ? params[0] : params
          const item = first?.data?.districtItem
          if (!item) return ''
          return [
            `<b>${item.district}</b>`,
            `平均负载率：<b>${item.loadRatio}%</b>`,
            `综合拥堵指数：<b>${item.congestionIndex}</b>`,
            `平均流量：${item.avgFlow} 辆/h`,
            `平均车速：${item.avgSpeed} km/h`,
            `卡口数：拥堵 ${item.congestedCount} / 缓行 ${item.slowCount} / 总计 ${item.stationCount}`
          ].join('<br/>')
        }
      },
      grid: { left: 20, right: 64, top: 18, bottom: 26, containLabel: true },
      xAxis: {
        type: 'value',
        name: '%',
        nameTextStyle: { color: textColor, fontSize: 11 },
        axisLabel: { color: textColor, fontSize: 11, formatter: '{value}%' },
        axisLine: { show: true, lineStyle: { color: axisLineColor } },
        splitLine: { lineStyle: { color: splitLineColor } },
        max: (val) => Math.max(120, Math.ceil((val.max || 0) / 10) * 10 + 15)
      },
      yAxis: {
        type: 'category',
        inverse: true,
        data: yData,
        axisLabel: { color: dark ? '#e2e8f0' : '#1e293b', fontSize: 12, fontWeight: 500 },
        axisLine: { lineStyle: { color: axisLineColor } },
        axisTick: { show: false }
      },
      series: [
        {
          name: '平均负载率',
          type: 'bar',
          barMaxWidth: 22,
          cursor: 'pointer',
          data: barData,
          label: {
            show: true,
            position: 'right',
            formatter: '{c}%',
            color: dark ? '#e2e8f0' : '#0f172a',
            fontSize: 12,
            fontWeight: 600
          }
        }
      ]
    },
    true
  )
  rankInitialized = true
}

async function selectStation(st, { silent = false } = {}) {
  if (!st) return
  selected.value = st
  const reqSeq = ++historyReqSeq
  try {
    const history = await http.get(`/stations/${st.id}/history?limit=96`)
    if (isUnmounted || reqSeq !== historyReqSeq) return
    selectedHistory.value = Array.isArray(history) ? history : []
    renderLineChart(selected.value, selectedHistory.value, false)
  } catch {
    if (!silent) {
      // http 拦截器已提示错误
    }
  }
}

function renderLineChart(st, history, fullRedraw = false) {
  if (!lineRef.value || !st) return
  if (!lineChart) lineChart = echarts.init(lineRef.value)
  const dark = isDark.value
  const xData = history.map((r) => String(r.recordTime).slice(11, 16))
  const flowData = history.map((r) => r.flowCount)
  const speedData = history.map((r) => r.avgSpeed)

  if (lineInitialized && !fullRedraw) {
    lineChart.setOption(
      {
        xAxis: { data: xData },
        series: [
          {
            name: '车流量',
            data: flowData,
            markLine: {
              data: [{ yAxis: st.flowThreshold, name: '警戒阈值' }]
            }
          },
          {
            name: '平均车速',
            data: speedData
          }
        ]
      },
      false
    )
    return
  }

  const textColor = dark ? '#cbd5e1' : '#475569'
  const splitLineColor = dark ? 'rgba(148, 163, 184, 0.16)' : '#e2e8f0'
  const axisLineColor = dark ? '#334155' : '#cbd5e1'

  lineChart.setOption(
    {
      backgroundColor: dark ? '#0f172a' : 'transparent',
      tooltip: {
        trigger: 'axis',
        backgroundColor: dark ? 'rgba(15, 23, 42, 0.94)' : 'rgba(255, 255, 255, 0.96)',
        borderColor: dark ? '#334155' : '#e2e8f0',
        textStyle: { color: dark ? '#f1f5f9' : '#0f172a' }
      },
      legend: {
        top: 0,
        data: ['车流量', '平均车速'],
        textStyle: { color: textColor, fontSize: 12 }
      },
      grid: { left: 52, right: 56, top: 42, bottom: 30 },
      xAxis: {
        type: 'category',
        data: xData,
        axisLabel: { color: textColor, fontSize: 11 },
        axisLine: { lineStyle: { color: axisLineColor } }
      },
      yAxis: [
        {
          type: 'value',
          name: '辆/h',
          nameTextStyle: { color: textColor, fontSize: 11 },
          axisLabel: { color: textColor, fontSize: 11 },
          splitLine: { lineStyle: { color: splitLineColor } }
        },
        {
          type: 'value',
          name: 'km/h',
          nameTextStyle: { color: textColor, fontSize: 11 },
          axisLabel: { color: textColor, fontSize: 11 },
          splitLine: { show: false }
        }
      ],
      series: [
        {
          name: '车流量',
          type: 'line',
          yAxisIndex: 0,
          smooth: true,
          data: flowData,
          lineStyle: { width: 2.2, color: dark ? '#38bdf8' : '#2563eb' },
          itemStyle: { color: dark ? '#38bdf8' : '#2563eb' },
          areaStyle: {
            color: dark ? 'rgba(56, 189, 248, 0.14)' : 'rgba(37, 99, 235, 0.14)'
          },
          markLine: {
            silent: true,
            lineStyle: { color: '#ef4444', type: 'dashed', width: 1.6 },
            label: { position: 'insideEndTop', formatter: '警戒阈值 {c}', color: '#ef4444', fontSize: 11 },
            data: [{ yAxis: st.flowThreshold, name: '警戒阈值' }]
          }
        },
        {
          name: '平均车速',
          type: 'line',
          yAxisIndex: 1,
          smooth: true,
          data: speedData,
          lineStyle: { width: 2, color: dark ? '#34d399' : '#059669' },
          itemStyle: { color: dark ? '#34d399' : '#059669' }
        }
      ]
    },
    true
  )
  lineInitialized = true
}

onMounted(() => {
  isUnmounted = false
  window.addEventListener('resize', handleResize)
  window.addEventListener('utfp-alert-event', handleWsAlertEvent)
  loadAll()
})

onUnmounted(() => {
  isUnmounted = true
  window.removeEventListener('resize', handleResize)
  window.removeEventListener('utfp-alert-event', handleWsAlertEvent)
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
  mapChart?.dispose()
  lineChart?.dispose()
  rankChart?.dispose()
  mapChart = null
  lineChart = null
  rankChart = null
  mapInitialized = false
  lineInitialized = false
  rankInitialized = false
})
</script>

<style scoped>
.dashboard-page {
  border-radius: 12px;
  padding: 14px;
  transition: background-color 0.2s, color 0.2s;
}
.theme-light {
  background: transparent;
  color: #0f172a;
}
.theme-dark {
  background: #0b1220;
  color: #e2e8f0;
}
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
.sim-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 9px 14px;
  margin-bottom: 14px;
  border-radius: 10px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  transition: background-color 0.2s, border-color 0.2s;
}
.theme-dark .sim-bar {
  background: #0f172a;
  border-color: #1e293b;
}
.sim-bar-left {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.sim-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 11px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  line-height: 1.4;
  border: 1px solid transparent;
  cursor: default;
}
.sim-status-pill.is-running {
  color: #15803d;
  background: #ecfdf5;
  border-color: #86efac;
}
.theme-dark .sim-status-pill.is-running {
  color: #4ade80;
  background: rgba(34, 197, 94, 0.14);
  border-color: rgba(34, 197, 94, 0.42);
}
.sim-status-pill.is-stopped {
  color: #475569;
  background: #f1f5f9;
  border-color: #cbd5e1;
}
.theme-dark .sim-status-pill.is-stopped {
  color: #94a3b8;
  background: #1e293b;
  border-color: #334155;
}
.sim-status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #94a3b8;
  flex-shrink: 0;
}
.theme-dark .sim-status-dot {
  background: #64748b;
}
.sim-status-dot.breathing {
  background: #22c55e;
  box-shadow: 0 0 0 0 rgba(34, 197, 94, 0.55);
  animation: sim-breathe 1.6s ease-in-out infinite;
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
.sim-tracked-meta {
  font-size: 12px;
  color: #64748b;
}
.sim-tracked-meta b {
  color: #0f172a;
}
.theme-dark .sim-tracked-meta {
  color: #94a3b8;
}
.theme-dark .sim-tracked-meta b {
  color: #e2e8f0;
}
.sim-bar-controls {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}
.sim-control-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.sim-switch-item {
  cursor: pointer;
  user-select: none;
}
.sim-control-label {
  font-size: 12px;
  color: #475569;
  white-space: nowrap;
}
.theme-dark .sim-control-label {
  color: #cbd5e1;
}
.sim-interval-select {
  width: 88px;
}
.sim-btn-group {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.theme-dark :deep(.sim-interval-select .el-select__wrapper) {
  background-color: #1e293b;
  box-shadow: 0 0 0 1px #334155 inset;
}
.theme-dark :deep(.sim-interval-select .el-select__selected-item),
.theme-dark :deep(.sim-interval-select .el-select__placeholder),
.theme-dark :deep(.sim-interval-select .el-select__caret) {
  color: #e2e8f0;
}
.theme-dark :deep(.theme-toggle-btn),
.theme-dark :deep(.sim-step-btn) {
  background-color: #1e293b;
  border-color: #334155;
  color: #e2e8f0;
}
.theme-dark :deep(.theme-toggle-btn:hover),
.theme-dark :deep(.sim-step-btn:hover:not(.is-disabled)) {
  background-color: #273549;
  border-color: #38bdf8;
  color: #f8fafc;
}
.theme-dark :deep(.sim-step-btn.is-disabled) {
  background-color: #162033;
  border-color: #1e293b;
  color: #64748b;
}
.theme-dark :deep(.sim-reset-btn.is-plain) {
  background-color: rgba(239, 68, 68, 0.12);
  border-color: rgba(248, 113, 113, 0.45);
  color: #fca5a5;
}
.theme-dark :deep(.sim-reset-btn.is-plain:hover:not(.is-disabled)) {
  background-color: #ef4444;
  border-color: #ef4444;
  color: #ffffff;
}
.theme-dark :deep(.sim-reset-btn.is-plain.is-disabled) {
  background-color: #162033;
  border-color: #1e293b;
  color: #64748b;
}
.mb { margin-bottom: 14px; }
.themed-card {
  transition: background-color 0.2s, border-color 0.2s, color 0.2s;
}
.theme-dark :deep(.el-card) {
  background: #0f172a;
  border-color: #1e293b;
  color: #e2e8f0;
}
.theme-dark :deep(.el-card__header) {
  border-bottom-color: #1e293b;
}
.card-heading {
  font-size: 14px;
}
.kpi-label { font-size: 12px; color: #64748b; }
.theme-dark .kpi-label { color: #94a3b8; }
.kpi-val { font-size: 24px; font-weight: 700; margin-top: 6px; }
.theme-dark .kpi-val { color: #38bdf8; }
.kpi-val.danger { color: #dc2626; }
.theme-dark .kpi-val.danger { color: #f87171; }
.between { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.geo-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: #475569;
}
.theme-dark .geo-legend { color: #cbd5e1; }
.legend-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.dot {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 50%;
}
.dot.smooth { background: #22c55e; }
.dot.slow { background: #f59e0b; }
.dot.jam { background: #ef4444; }
.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: #475569;
  margin-bottom: 10px;
}
.theme-dark .meta { color: #94a3b8; }
.theme-dark .meta b { color: #f1f5f9; }
.toolbar-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.mw-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.mw-badges.is-clickable {
  cursor: pointer;
  padding: 3px 6px;
  border-radius: 8px;
  border: 1px solid transparent;
  transition: background-color 0.18s ease, border-color 0.18s ease;
}
.mw-badges.is-clickable:hover {
  background: rgba(37, 99, 235, 0.06);
  border-color: rgba(37, 99, 235, 0.22);
}
.theme-dark .mw-badges.is-clickable:hover {
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.32);
}
.monitor-trigger-btn {
  font-weight: 600;
}
.theme-dark :deep(.monitor-trigger-btn) {
  background: linear-gradient(135deg, #0284c7, #2563eb);
  border-color: #38bdf8;
  color: #f8fafc;
}
.theme-dark :deep(.monitor-trigger-btn:hover) {
  background: linear-gradient(135deg, #0ea5e9, #3b82f6);
  border-color: #7dd3fc;
}
.quick-jumps {
  display: flex;
  gap: 12px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}
.jump-btn {
  min-width: 136px;
  font-weight: 600;
}
.ranking-card {
  margin-top: 16px;
}
.rank-hint {
  font-size: 12px;
  color: #64748b;
}
.theme-dark .rank-hint {
  color: #94a3b8;
}
</style>
