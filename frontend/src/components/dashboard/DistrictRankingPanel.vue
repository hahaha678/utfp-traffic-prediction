<template>
  <el-card shadow="never" :class="['themed-card', 'ranking-card', isDark ? 'is-dark' : 'is-light']">
    <template #header>
      <div class="between">
        <strong class="card-heading">济南各行政区拥堵排名（按平均负载率）</strong>
        <span class="rank-hint">点击柱条联动查看该区最拥堵卡口</span>
      </div>
    </template>
    <div ref="rankRef" style="height: 260px; width: 100%"></div>
  </el-card>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue'
import { useECharts } from '../../composables/useECharts'
import { loadRatioColor, pickMostCongestedStation } from './dashboardHelpers'

const props = defineProps({
  districtRanking: {
    type: Array,
    default: () => []
  },
  stations: {
    type: Array,
    default: () => []
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const emit = defineEmits(['select-station'])

const rankRef = ref(null)
let rankInitialized = false

const { setOption } = useECharts(rankRef, {
  autoResize: true,
  onClick: (params) => {
    const district = params.data?.districtItem?.district || params.name
    if (!district) return
    const bestStation = pickMostCongestedStation(props.stations, district)
    if (bestStation) {
      emit('select-station', bestStation)
    }
  }
})

function renderDistrictRanking(fullRedraw = false) {
  if (!rankRef.value) return
  const dark = props.isDark
  const textColor = dark ? '#cbd5e1' : '#475569'
  const splitLineColor = dark ? 'rgba(148, 163, 184, 0.16)' : '#e2e8f0'
  const axisLineColor = dark ? '#334155' : '#cbd5e1'
  const rows = props.districtRanking || []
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
    setOption(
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

  const inst = setOption(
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
  if (inst) {
    rankInitialized = true
  }
}

onMounted(() => {
  renderDistrictRanking(true)
})

watch(
  () => props.districtRanking,
  () => {
    renderDistrictRanking(false)
  }
)

watch(
  () => props.isDark,
  () => {
    renderDistrictRanking(true)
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
.ranking-card {
  margin-top: 16px;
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
.rank-hint {
  font-size: 12px;
  color: #64748b;
}
.themed-card.is-dark .rank-hint {
  color: #94a3b8;
}
</style>
