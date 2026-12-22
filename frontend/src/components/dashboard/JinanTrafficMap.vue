<template>
  <el-card shadow="never" :class="['themed-card', isDark ? 'is-dark' : 'is-light']">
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
</template>

<script setup>
import { onMounted, ref, watch } from 'vue'
import echarts from '../../utils/echarts'
import jinanGeo from '../../assets/geo/jinan.json'
import { useECharts } from '../../composables/useECharts'
import { levelColor, levelText } from './dashboardHelpers'

if (!echarts.getMap('jinan')) {
  echarts.registerMap('jinan', jinanGeo)
}

const props = defineProps({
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

const mapRef = ref(null)
let mapInitialized = false

const { setOption } = useECharts(mapRef, {
  autoResize: true,
  onClick: (params) => {
    if (params.data?.station) {
      emit('select-station', params.data.station)
    }
  }
})

function renderMap(fullRedraw = false) {
  if (!mapRef.value) return
  const dark = props.isDark
  const pts = (props.stations || []).map((s) => ({
    name: s.stationName,
    value: [Number(s.longitude), Number(s.latitude), s.flowCount],
    station: s,
    itemStyle: { color: levelColor(s.congestionLevel) }
  }))

  if (mapInitialized && !fullRedraw) {
    setOption(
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

  const inst = setOption(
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
          borderWidth: 1.4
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
  if (inst) {
    mapInitialized = true
  }
}

onMounted(() => {
  renderMap(true)
})

watch(
  () => props.stations,
  () => {
    renderMap(false)
  }
)

watch(
  () => props.isDark,
  () => {
    renderMap(true)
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
.geo-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: #475569;
}
.themed-card.is-dark .geo-legend {
  color: #cbd5e1;
}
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
.dot.smooth {
  background: #22c55e;
}
.dot.slow {
  background: #f59e0b;
}
.dot.jam {
  background: #ef4444;
}
</style>
