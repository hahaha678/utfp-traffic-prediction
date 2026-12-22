<template>
  <div>
    <el-card shadow="never" style="margin-bottom: 14px">
      <el-form :inline="true" :model="form">
        <el-form-item label="监测卡口">
          <el-select v-model="form.stationId" style="width: 240px">
            <el-option
              v-for="s in stations"
              :key="s.id"
              :label="`${s.stationName} (${s.district})`"
              :value="s.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="预测步长">
          <el-select v-model="form.horizonSteps" style="width: 170px">
            <el-option label="未来 1 小时 (4步)" :value="4" />
            <el-option label="未来 1.5 小时 (6步)" :value="6" />
            <el-option label="未来 2 小时 (8步)" :value="8" />
            <el-option label="未来 3 小时 (12步)" :value="12" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-checkbox v-model="form.autoAlert">超阈值自动生成前瞻预警</el-checkbox>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="loading" @click="runCompare">
            开始三模型时空对比预测
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-row :gutter="16" style="margin-bottom: 16px">
      <el-col :xs="24" :lg="14">
        <el-card shadow="never">
          <template #header>
            <div class="between">
              <strong>
                {{ result?.stationName ? `${result.stationName} — ` : '' }}历史实测与三模型短时流量预测对比
              </strong>
              <div v-if="runtimeState" class="header-tags">
                <el-tag size="small" :type="runtimeState.tagType" effect="light">
                  {{ runtimeState.tagText }}
                </el-tag>
                <el-tag size="small" :type="getModelTagType(primaryModelName)" effect="plain">
                  主模型：{{ primaryModelName }}
                </el-tag>
              </div>
            </div>
          </template>

          <el-alert
            v-if="runtimeState"
            :title="runtimeState.bannerTitle"
            :description="runtimeState.bannerDesc"
            :type="runtimeState.alertType"
            :closable="false"
            show-icon
            style="margin-bottom: 12px"
          />

          <div v-show="result" ref="chartRef" style="height: 360px; width: 100%"></div>
          <el-empty
            v-if="!result"
            style="height: 360px"
            description="请选择监测卡口与预测步长，点击上方「开始三模型时空对比预测」发起查询"
          />
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="10">
        <PredictMetricsCard
          :result="result"
          :primary-model-name="primaryModelName"
          :st-gru-column-label="stGruColumnLabel"
          :metrics-rows="metricsRows"
          :dispatching="dispatching"
          @dispatch="dispatchAlert(false)"
          @go-alerts="goAlerts"
        />
      </el-col>
    </el-row>

    <PredictHistoryCard
      :history-list="historyList"
      :loading="historyLoading"
      :station-map="stationMap"
      @refresh="loadHistory"
    />
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api/http'
import { useECharts } from '../composables/useECharts'
import {
  buildThreeModelMetricsRows,
  formatDateTime,
  getModelTagType,
  isStGruActualModel
} from '../utils/metrics'
import PredictMetricsCard from '../components/predict/PredictMetricsCard.vue'
import PredictHistoryCard from '../components/predict/PredictHistoryCard.vue'

const AUTO_ALERT_KEY = 'utfp_predict_auto_alert'

const route = useRoute()
const router = useRouter()

const stations = ref([])
const loading = ref(false)
const dispatching = ref(false)
const historyLoading = ref(false)
const result = ref(null)
const historyList = ref([])
const chartRef = ref(null)

const { setOption, resize } = useECharts(chartRef)

const form = reactive({
  stationId: null,
  horizonSteps: 6,
  autoAlert: localStorage.getItem(AUTO_ALERT_KEY) === 'true'
})

watch(
  () => form.autoAlert,
  (val) => {
    localStorage.setItem(AUTO_ALERT_KEY, String(Boolean(val)))
  }
)

const stationMap = computed(() => {
  const m = new Map()
  for (const s of stations.value) {
    m.set(Number(s.id), `${s.stationName} (${s.district})`)
  }
  return m
})

const isStGruActual = computed(() => isStGruActualModel(result.value))

const primaryModelName = computed(() => {
  if (!result.value) return '-'
  if (result.value.modelName) return result.value.modelName
  if (result.value.fallback) return 'MLP_NN_FALLBACK'
  return isStGruActual.value ? 'ST_GRU' : 'MLP_NN'
})

const stGruColumnLabel = computed(() => {
  if (!result.value) return 'ST_GRU'
  if (result.value.fallback) return 'ST_GRU(降级)'
  if (!isStGruActual.value) return 'ST_GRU(回退)'
  return 'ST_GRU'
})

const runtimeState = computed(() => {
  if (!result.value) return null
  if (result.value.fallback) {
    const used = result.value.stGruModelUsed || 'MLP_NN_FALLBACK'
    return {
      mode: 'OFFLINE_FALLBACK',
      tagType: 'warning',
      tagText: '离线降级（本地启发式曲线）',
      alertType: 'warning',
      bannerTitle: '当前处于离线降级模式（本地启发式曲线，非 ONNX / MLP 推理）',
      bannerDesc: `Python 时空预测微服务暂不可达，已切换至 Java 本地启发式降级（主模型：${primaryModelName.value}，ST_GRU 槽位降级标识：${used}）。`
    }
  }
  if (isStGruActual.value) {
    return {
      mode: 'ONLINE_ST_GRU',
      tagType: 'success',
      tagText: 'Python 在线 · ST_GRU 深度学习就绪',
      alertType: 'success',
      bannerTitle: 'Python 时空服务在线 · ST_GRU 深度学习模型就绪运行',
      bannerDesc: 'ONNX 时空图卷积循环网络（ST_GRU）已正常推理并作为主模型，同屏叠加轻量神经网络（MLP_NN）与指数平滑基线（EWMA）进行三模型对比。'
    }
  }
  const fallbackTarget = result.value.stGruModelUsed || 'MLP_NN'
  const reason =
    result.value.dlModelReady === false
      ? 'ONNX 深度学习模型尚未就绪'
      : result.value.dlModelReady === true
        ? '该卡口历史时间步不足'
        : '深度学习模型未就绪或历史步数不足'
  return {
    mode: 'ONLINE_ST_GRU_FALLBACK',
    tagType: 'warning',
    tagText: `Python 在线 · ST_GRU 回退至 ${fallbackTarget}`,
    alertType: 'info',
    bannerTitle: `Python 时空服务在线 · ST_GRU 槽位已自动回退至 ${fallbackTarget}`,
    bannerDesc: `因${reason}，ST_GRU 对比槽位内部回退至 ${fallbackTarget} 输出，当前主模型峰值与预警口径按 ${primaryModelName.value} 计算。`
  }
})

const metricsRows = computed(() => buildThreeModelMetricsRows(result.value))

function goAlerts(stationId) {
  router.push({ path: '/alerts', query: { stationId } })
}

async function loadHistory() {
  historyLoading.value = true
  try {
    const data = await http.get('/predictions/history')
    historyList.value = Array.isArray(data) ? data : []
  } finally {
    historyLoading.value = false
  }
}

async function runCompare() {
  if (!form.stationId) return
  loading.value = true
  try {
    const data = await http.post('/predictions/compare', {
      stationId: form.stationId,
      horizonSteps: form.horizonSteps,
      autoAlert: form.autoAlert
    })
    result.value = data
    await nextTick()
    renderChart(data)
    if (data.fallback) {
      ElMessage.warning('Python 预测服务离线，已降级为本地对比预测（启发式曲线）')
    } else if (!isStGruActualModel(data)) {
      const target = data.stGruModelUsed || 'MLP_NN'
      const alertSuffix = data.alertId ? `，已生成前瞻预警 #${data.alertId}` : ''
      ElMessage.info(`三模型对比预测完成（ST_GRU 回退至 ${target}${alertSuffix}）`)
    } else if (data.alertId) {
      ElMessage.success(`三模型对比预测完成（ST_GRU 主模型），已生成前瞻预警 #${data.alertId}`)
    } else {
      ElMessage.success('三模型对比预测完成（ST_GRU 深度学习主模型）')
    }
    await loadHistory()

    if (data.duplicateDetected && data.existingAlertId) {
      await promptDuplicateCreate(data.existingAlertId, data.existingAlertTime)
    }
  } finally {
    loading.value = false
  }
}

async function promptDuplicateCreate(existingId, existingTime) {
  const stName = result.value?.stationName || '当前卡口'
  const timeText = existingTime ? `（创建时间：${formatDateTime(existingTime)}）` : ''
  try {
    await ElMessageBox.confirm(
      `「${stName}」当前已存在待处理的前瞻预警工单 #${existingId}${timeText}。是否仍要继续创建一条新的预警工单？`,
      '发现重复待处理工单',
      {
        type: 'warning',
        confirmButtonText: '继续创建新工单',
        cancelButtonText: '暂不创建'
      }
    )
    await dispatchAlert(true)
  } catch {
    ElMessage.info(`已取消重复建单，可直接前往处理现有预警 #${existingId}`)
  }
}

async function dispatchAlert(forceCreate = false) {
  if (!result.value) return
  dispatching.value = true
  try {
    const resp = await http.post('/alerts/dispatch', {
      stationId: result.value.stationId,
      predictionId: result.value.taskId || null,
      peakFlow: result.value.peakFlow,
      peakTime: result.value.peakTime,
      modelName: result.value.modelName || 'MLP_NN',
      forceCreate: Boolean(forceCreate)
    })
    if (resp?.duplicateDetected && resp?.existingAlert) {
      result.value.existingAlertId = resp.existingAlert.id
      dispatching.value = false
      await promptDuplicateCreate(resp.existingAlert.id, resp.existingAlert.createdAt)
      return
    }
    const alertObj = resp?.alert
    if (alertObj?.id) {
      result.value.alertId = alertObj.id
      result.value.existingAlertId = null
      ElMessage.success(`已创建前瞻预警工单 #${alertObj.id}`)
    }
  } finally {
    dispatching.value = false
  }
}

function renderChart(data) {
  if (!chartRef.value) return

  const hist = Array.isArray(data.recentHistory) ? data.recentHistory : []
  const stGruPred = Array.isArray(data.stGru?.predictedSeries) ? data.stGru.predictedSeries : []
  const mlpPred = Array.isArray(data.mlpNn?.predictedSeries) ? data.mlpNn.predictedSeries : []
  const ewmaPred = Array.isArray(data.ewma?.predictedSeries) ? data.ewma.predictedSeries : []

  const longestPred = [stGruPred, mlpPred, ewmaPred].reduce(
    (best, cur) => (cur.length > best.length ? cur : best),
    []
  )
  const predTimes = longestPred.map((i) => i.time)

  const xLabels = [...hist.map((i) => i.time), ...predTimes]
  const histSeries = [...hist.map((i) => i.flow), ...predTimes.map(() => null)]

  const anchor = hist.length ? hist[hist.length - 1].flow : null
  const padNulls = hist.length > 0 ? hist.slice(0, -1).map(() => null) : []

  const buildPredSeries = (pred) => [
    ...padNulls,
    ...(hist.length ? [anchor] : []),
    ...pred.map((i) => i.flow)
  ]

  const stGruReal = isStGruActualModel(data)
  const stGruFallbackLabel = data.stGruModelUsed || (data.fallback ? 'MLP_NN_FALLBACK' : 'MLP_NN')
  const stGruLabel = data.fallback
    ? `ST_GRU 槽位 (离线降级: ${stGruFallbackLabel})`
    : stGruReal
      ? '时空深度学习 (ST_GRU)'
      : `ST_GRU 槽位 (回退: ${stGruFallbackLabel})`

  const mlpLabel = data.fallback
    ? '本地启发式降级 (MLP_NN_FALLBACK)'
    : '轻量神经网络 (MLP_NN)'
  const ewmaLabel = '指数平滑基线 (EWMA)'

  const thresholdMarkLine = {
    silent: true,
    lineStyle: { color: '#dc2626', type: 'dashed', width: 1.8 },
    label: { position: 'insideEndTop', formatter: '警戒阈值 {c}', color: '#dc2626' },
    data: [{ yAxis: data.threshold, name: '拥堵警戒阈值' }]
  }

  const series = [
    {
      name: '历史实测',
      type: 'line',
      data: histSeries,
      smooth: true,
      lineStyle: { width: 2.5, color: '#0f172a' },
      itemStyle: { color: '#0f172a' }
    }
  ]

  const legendData = ['历史实测']

  if (stGruPred.length > 0) {
    legendData.push(stGruLabel)
    series.push({
      name: stGruLabel,
      type: 'line',
      data: buildPredSeries(stGruPred),
      smooth: true,
      lineStyle: stGruReal
        ? { width: 2.8, type: 'solid', color: '#7c3aed' }
        : {
            width: 2.0,
            type: data.fallback ? 'dotted' : 'dashed',
            color: data.fallback ? '#94a3b8' : '#a855f7'
          },
      itemStyle: {
        color: stGruReal ? '#7c3aed' : data.fallback ? '#94a3b8' : '#a855f7'
      }
    })
  }

  legendData.push(mlpLabel, ewmaLabel)
  series.push(
    {
      name: mlpLabel,
      type: 'line',
      data: buildPredSeries(mlpPred),
      smooth: true,
      lineStyle: { width: 2.4, type: 'dashed', color: '#2563eb' },
      itemStyle: { color: '#2563eb' },
      markLine: thresholdMarkLine
    },
    {
      name: ewmaLabel,
      type: 'line',
      data: buildPredSeries(ewmaPred),
      smooth: true,
      lineStyle: { width: 2.0, type: 'dotted', color: '#f59e0b' },
      itemStyle: { color: '#f59e0b' }
    }
  )

  setOption(
    {
      tooltip: { trigger: 'axis' },
      legend: {
        top: 4,
        type: 'scroll',
        data: legendData
      },
      grid: { left: 52, right: 26, top: 52, bottom: 32 },
      xAxis: { type: 'category', data: xLabels, boundaryGap: false },
      yAxis: { type: 'value', name: '辆/h' },
      series
    },
    true
  )
  resize()
}

function applyQueryStation() {
  const qId = route.query.stationId ? Number(route.query.stationId) : null
  if (qId && stations.value.some((s) => Number(s.id) === qId)) {
    form.stationId = qId
    return true
  }
  return false
}

watch(
  () => route.query.stationId,
  () => {
    if (stations.value.length && applyQueryStation()) {
      runCompare()
    }
  }
)

onMounted(async () => {
  const data = await http.get('/stations')
  stations.value = Array.isArray(data) ? data : []
  loadHistory()
  if (stations.value.length) {
    // 区分进入逻辑：
    // 1) 从大屏点击“去短时预测”带 stationId 参数进入 -> 自动选中该卡口并立即执行一次预测
    // 2) 从顶部导航栏直接进入（无 stationId）-> 仅默认选中第一个卡口，不自动发起查询
    if (applyQueryStation()) {
      await runCompare()
    } else {
      form.stationId = stations.value[0].id
    }
  }
})
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.header-tags { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
</style>
