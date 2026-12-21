<template>
  <div :class="['dashboard-page', isDark ? 'theme-dark' : 'theme-light']">
    <div class="toolbar">
      <div class="toolbar-title">
        <span class="pulse-dot"></span>
        <span>济南路网运行态势实时监测</span>
      </div>
      <div class="toolbar-actions">
        <div v-if="mwStatus" class="mw-badges">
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
        </div>
        <el-button size="small" @click="toggleTheme">
          {{ isDark ? '☀ 切换浅色办公' : '🌙 切换深色大屏' }}
        </el-button>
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
  </div>
</template>

<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import * as echarts from 'echarts'
import jinanGeo from '../assets/geo/jinan.json'
import http from '../api/http'

echarts.registerMap('jinan', jinanGeo)

const THEME_KEY = 'utfp_dashboard_theme'
const router = useRouter()

const isDark = ref(localStorage.getItem(THEME_KEY) === 'dark')
const summary = ref({})
const mwStatus = ref(null)
const stations = ref([])
const selected = ref(null)
const selectedHistory = ref([])
const mapRef = ref(null)
const lineRef = ref(null)
let mapChart = null
let lineChart = null

const levelText = (l) => (l === 2 ? '拥堵' : l === 1 ? '缓行' : '畅通')
const levelType = (l) => (l === 2 ? 'danger' : l === 1 ? 'warning' : 'success')
const levelColor = (l) => (l === 2 ? '#ef4444' : l === 1 ? '#f59e0b' : '#22c55e')

function toggleTheme() {
  isDark.value = !isDark.value
  localStorage.setItem(THEME_KEY, isDark.value ? 'dark' : 'light')
  renderMap()
  if (selected.value) {
    renderLineChart(selected.value, selectedHistory.value)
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
}

async function loadAll() {
  const [s, ms, mw] = await Promise.all([
    http.get('/dashboard/summary'),
    http.get('/dashboard/map-stations'),
    http.get('/system/middleware-status').catch(() => null)
  ])
  summary.value = s
  stations.value = ms
  mwStatus.value = mw
  renderMap()
  if (stations.value.length) {
    await selectStation(stations.value[0])
  }
}

function renderMap() {
  if (!mapRef.value) return
  if (!mapChart) mapChart = echarts.init(mapRef.value)
  const dark = isDark.value
  const pts = stations.value.map((s) => ({
    name: s.stationName,
    value: [Number(s.longitude), Number(s.latitude), s.flowCount],
    station: s,
    itemStyle: { color: levelColor(s.congestionLevel) }
  }))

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

  mapChart.off('click')
  mapChart.on('click', (params) => {
    if (params.data?.station) selectStation(params.data.station)
  })
}

async function selectStation(st) {
  selected.value = st
  const history = await http.get(`/stations/${st.id}/history?limit=96`)
  selectedHistory.value = Array.isArray(history) ? history : []
  renderLineChart(st, selectedHistory.value)
}

function renderLineChart(st, history) {
  if (!lineRef.value) return
  if (!lineChart) lineChart = echarts.init(lineRef.value)
  const dark = isDark.value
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
        data: history.map((r) => String(r.recordTime).slice(11, 16)),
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
          data: history.map((r) => r.flowCount),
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
          data: history.map((r) => r.avgSpeed),
          lineStyle: { width: 2, color: dark ? '#34d399' : '#059669' },
          itemStyle: { color: dark ? '#34d399' : '#059669' }
        }
      ]
    },
    true
  )
}

onMounted(() => {
  window.addEventListener('resize', handleResize)
  loadAll()
})

onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  mapChart?.dispose()
  lineChart?.dispose()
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
</style>
