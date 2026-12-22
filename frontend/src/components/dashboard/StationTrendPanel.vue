<template>
  <el-card shadow="never" :class="['themed-card', isDark ? 'is-dark' : 'is-light']">
    <template #header>
      <div class="between">
        <strong class="card-heading">
          {{ station?.stationName || '请选择卡口' }} — 24h 流量与车速
        </strong>
        <el-tag v-if="station" :type="levelType(station.congestionLevel)">
          {{ levelText(station.congestionLevel) }}
        </el-tag>
      </div>
    </template>
    <div v-if="station" class="meta">
      <span
        >行政区：<b>{{ station.district }}</b></span
      >
      <span
        >实时流量：<b>{{ station.flowCount }}</b> 辆/h</span
      >
      <span
        >车速：<b>{{ station.avgSpeed }}</b> km/h</span
      >
      <span
        >阈值：<b>{{ station.flowThreshold }}</b> 辆/h</span
      >
    </div>
    <div v-if="station" class="quick-jumps">
      <el-button type="primary" size="default" class="jump-btn" @click="goPredict">
        去短时预测
      </el-button>
      <el-button type="warning" size="default" plain class="jump-btn" @click="goAlerts">
        去 AI 预警处置
      </el-button>
    </div>
    <div ref="lineRef" style="height: 390px; width: 100%"></div>
  </el-card>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useECharts } from '../../composables/useECharts'
import { levelText, levelType } from './dashboardHelpers'

const props = defineProps({
  station: {
    type: Object,
    default: null
  },
  history: {
    type: Array,
    default: () => []
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const router = useRouter()
const lineRef = ref(null)
let lineInitialized = false

const { setOption } = useECharts(lineRef, { autoResize: true })

function goPredict() {
  if (!props.station) return
  router.push({ path: '/predict', query: { stationId: props.station.id } })
}

function goAlerts() {
  if (!props.station) return
  router.push({ path: '/alerts', query: { stationId: props.station.id } })
}

function renderLineChart(fullRedraw = false) {
  const st = props.station
  if (!lineRef.value || !st) return
  const dark = props.isDark
  const rows = props.history || []
  const xData = rows.map((r) => String(r.recordTime).slice(11, 16))
  const flowData = rows.map((r) => r.flowCount)
  const speedData = rows.map((r) => r.avgSpeed)

  if (lineInitialized && !fullRedraw) {
    setOption(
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

  const inst = setOption(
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
            label: {
              position: 'insideEndTop',
              formatter: '警戒阈值 {c}',
              color: '#ef4444',
              fontSize: 11
            },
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
  if (inst) {
    lineInitialized = true
  }
}

onMounted(() => {
  if (props.station) {
    renderLineChart(true)
  }
})

watch(
  () => [props.station, props.history],
  () => {
    if (props.station) {
      renderLineChart(false)
    }
  }
)

watch(
  () => props.isDark,
  () => {
    if (props.station) {
      renderLineChart(true)
    }
  }
)
</script>

<style scoped>
.themed-card {
  transition:
    background-color 0.2s,
    border-color 0.2s,
    color 0.2s;
}
.themed-card.is-dark {
  background: #0f172a;
  border-color: #1e293b;
  color: #e2e8f0;
}
.themed-card.is-dark :deep(.el-card__header) {
  border-bottom-color: #1e293b;
}
.between {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.card-heading {
  font-size: 14px;
}
.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: #475569;
  margin-bottom: 10px;
}
.themed-card.is-dark .meta {
  color: #94a3b8;
}
.themed-card.is-dark .meta b {
  color: #f1f5f9;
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
</style>
