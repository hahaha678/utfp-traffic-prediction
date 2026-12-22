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
            开始双模型时空对比预测
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-row :gutter="16" style="margin-bottom: 16px">
      <el-col :xs="24" :lg="16">
        <el-card shadow="never">
          <template #header>
            <div class="between">
              <strong>
                {{ result?.stationName ? `${result.stationName} — ` : '' }}历史实测与双模型短时流量预测对比
              </strong>
              <div class="header-tags">
                <el-tag v-if="result?.fallback" size="small" type="warning" effect="light">
                  离线降级（本地启发式曲线，非 MLP）
                </el-tag>
                <el-tag v-else-if="result" size="small" type="success" effect="light">
                  Python 时空服务在线
                </el-tag>
              </div>
            </div>
          </template>
          <div v-show="result" ref="chartRef" style="height: 360px; width: 100%"></div>
          <el-empty
            v-if="!result"
            style="height: 360px"
            description="请选择监测卡口与预测步长，点击上方「开始双模型时空对比预测」发起查询"
          />
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="8">
        <el-card shadow="never" style="height: 100%">
          <template #header>
            <div class="between">
              <strong>双模型误差指标对比</strong>
              <span class="header-sub">越低越优</span>
            </div>
          </template>

          <div v-if="result">
            <el-table :data="metricsRows" border size="small" style="width: 100%">
              <el-table-column label="指标" min-width="112">
                <template #default="{ row }">
                  <div class="metric-label-cell">
                    <span>{{ row.label }}</span>
                    <el-tooltip :content="row.tip" placement="top" effect="dark" :max-width="260">
                      <el-icon class="tip-icon"><QuestionFilled /></el-icon>
                    </el-tooltip>
                  </div>
                </template>
              </el-table-column>
              <el-table-column :label="result?.fallback ? '启发式降级' : 'MLP_NN'" align="right" min-width="92">
                <template #default="{ row }">
                  <span :class="{ 'best-val': row.winner === 'MLP_NN' }">
                    {{ row.mlp }}{{ row.unit }}
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="EWMA" align="right" min-width="86">
                <template #default="{ row }">
                  <span :class="{ 'best-val': row.winner === 'EWMA' }">
                    {{ row.ewma }}{{ row.unit }}
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="更优" align="center" width="76">
                <template #default="{ row }">
                  <el-tag
                    v-if="row.winner !== 'TIE'"
                    size="small"
                    :type="row.winner === 'MLP_NN' ? 'primary' : 'warning'"
                    effect="light"
                  >
                    {{ row.winner === 'MLP_NN' ? (result?.fallback ? '启发式' : 'MLP') : 'EWMA' }}
                  </el-tag>
                  <span v-else class="tie-text">持平</span>
                </template>
              </el-table-column>
            </el-table>

            <div class="peak-box">
              <div class="m-item">
                <span>{{ result?.fallback ? '预测峰值流量 (启发式降级)' : '预测峰值流量 (MLP_NN)' }}</span>
                <b>{{ result.peakFlow }} 辆/h</b>
              </div>
              <div class="m-item">
                <span>预计峰值时刻</span>
                <b>{{ result.peakTime || '-' }}</b>
              </div>
              <div class="m-item">
                <span>拥堵警戒阈值</span>
                <b>{{ result.threshold }} 辆/h</b>
              </div>
            </div>

            <el-alert
              style="margin-top: 12px"
              :type="result.alertTriggered ? 'error' : 'success'"
              :closable="false"
              show-icon
            >
              <template #title>
                <div class="alert-title-row">
                  <span>
                    {{
                      result.alertTriggered
                        ? result.alertId
                          ? `超出警戒阈值，已创建前瞻预警工单 #${result.alertId}`
                          : result.existingAlertId
                            ? `超出警戒阈值（该卡口已有待处理预警 #${result.existingAlertId}，未重复创建）`
                            : '预测峰值超出警戒阈值，可手动派发预警工单'
                        : '预测流量平稳，处于安全阈值内'
                    }}
                  </span>
                </div>
              </template>
            </el-alert>

            <div v-if="result.alertTriggered" class="dispatch-bar">
              <el-button
                v-if="result.existingAlertId && !result.alertId"
                type="primary"
                plain
                @click="goAlerts(result.stationId)"
              >
                查看现有预警 (#{{ result.existingAlertId }}) →
              </el-button>
              <el-button
                v-if="!result.alertId"
                type="danger"
                :loading="dispatching"
                @click="dispatchAlert(false)"
              >
                主动派发预警工单
              </el-button>
              <el-button
                v-else
                type="primary"
                plain
                @click="goAlerts(result.stationId)"
              >
                前往预警中心处置 (#{{ result.alertId }}) →
              </el-button>
            </div>
          </div>
          <el-empty v-else description="点击“开始双模型时空对比预测”查看评估指标" />
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never">
      <template #header>
        <div class="between">
          <strong>历史预测任务记录</strong>
          <el-button size="small" :loading="historyLoading" @click="loadHistory">刷新记录</el-button>
        </div>
      </template>
      <el-table :data="historyList" stripe v-loading="historyLoading" max-height="320" empty-text="暂无预测任务记录">
        <el-table-column prop="id" label="ID" width="76" align="center" />
        <el-table-column label="监测卡口" min-width="180">
          <template #default="{ row }">
            {{ stationMap.get(Number(row.stationId)) || `卡口 #${row.stationId}` }}
          </template>
        </el-table-column>
        <el-table-column prop="modelName" label="预测模型" width="170">
          <template #default="{ row }">
            <el-tag size="small" :type="modelTagType(row.modelName)" effect="light">
              {{ row.modelName }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="horizonSteps" label="步长" width="84" align="center">
          <template #default="{ row }">{{ row.horizonSteps }} 步</template>
        </el-table-column>
        <el-table-column prop="mae" label="MAE" width="100" align="right">
          <template #default="{ row }">{{ formatMetric(row.mae) }}</template>
        </el-table-column>
        <el-table-column prop="rmse" label="RMSE" width="100" align="right">
          <template #default="{ row }">{{ formatMetric(row.rmse) }}</template>
        </el-table-column>
        <el-table-column prop="mape" label="MAPE (%)" width="110" align="right">
          <template #default="{ row }">{{ formatMetric(row.mape) }}</template>
        </el-table-column>
        <el-table-column prop="createdAt" label="执行时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import * as echarts from 'echarts'
import { ElMessage, ElMessageBox } from 'element-plus'
import { QuestionFilled } from '@element-plus/icons-vue'
import http from '../api/http'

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
let chart = null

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

const metricsRows = computed(() => {
  if (!result.value) return []
  const m1 = result.value.mlpNn?.metrics || {}
  const m2 = result.value.ewma?.metrics || {}
  const compare = (a, b) => {
    const na = Number(a)
    const nb = Number(b)
    if (Number.isNaN(na) || Number.isNaN(nb) || Math.abs(na - nb) < 1e-6) return 'TIE'
    return na < nb ? 'MLP_NN' : 'EWMA'
  }
  return [
    {
      label: 'MAE',
      tip: '平均绝对误差（Mean Absolute Error）：预测值与实测值绝对偏差的平均值，单位为辆/h，数值越小说明平均偏差越小。',
      mlp: formatMetric(m1.mae),
      ewma: formatMetric(m2.mae),
      unit: '',
      winner: compare(m1.mae, m2.mae)
    },
    {
      label: 'RMSE',
      tip: '均方根误差（Root Mean Square Error）：对大误差更敏感的平方平均开方指标，单位为辆/h，能突出高峰突变时的稳定性。',
      mlp: formatMetric(m1.rmse),
      ewma: formatMetric(m2.rmse),
      unit: '',
      winner: compare(m1.rmse, m2.rmse)
    },
    {
      label: 'MAPE',
      tip: '平均绝对百分比误差（Mean Absolute Percentage Error）：误差相对于实测流量的百分比，便于跨卡口横向对比精度。',
      mlp: formatMetric(m1.mape),
      ewma: formatMetric(m2.mape),
      unit: '%',
      winner: compare(m1.mape, m2.mape)
    }
  ]
})

function formatMetric(v) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '-'
  return Number(v).toFixed(2)
}

function formatTime(val) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
}

function modelTagType(name) {
  const n = String(name || '').toUpperCase()
  if (n.includes('FALLBACK')) return 'warning'
  if (n.includes('MLP')) return 'primary'
  if (n.includes('EWMA')) return 'success'
  return 'info'
}

function handleResize() {
  chart?.resize()
}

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
      ElMessage.warning('Python 预测服务离线，已降级为本地对比预测')
    } else if (data.alertId) {
      ElMessage.success(`双模型对比预测完成，已生成前瞻预警 #${data.alertId}`)
    } else {
      ElMessage.success('双模型对比预测完成')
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
  const timeText = existingTime ? `（创建时间：${formatTime(existingTime)}）` : ''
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
  if (!chart) chart = echarts.init(chartRef.value)

  const hist = data.recentHistory || []
  const mlpPred = data.mlpNn?.predictedSeries || []
  const ewmaPred = data.ewma?.predictedSeries || []

  const predTimes = mlpPred.length >= ewmaPred.length
    ? mlpPred.map((i) => i.time)
    : ewmaPred.map((i) => i.time)

  const xLabels = [...hist.map((i) => i.time), ...predTimes]
  const histSeries = [...hist.map((i) => i.flow), ...predTimes.map(() => null)]

  const anchor = hist.length ? hist[hist.length - 1].flow : null
  const padNulls = hist.length > 0 ? hist.slice(0, -1).map(() => null) : []

  const mlpSeries = [
    ...padNulls,
    ...(hist.length ? [anchor] : []),
    ...mlpPred.map((i) => i.flow)
  ]
  const ewmaSeries = [
    ...padNulls,
    ...(hist.length ? [anchor] : []),
    ...ewmaPred.map((i) => i.flow)
  ]

  const primaryLabel = data.fallback ? '本地启发式降级 (非 MLP)' : '轻量神经网络 (MLP_NN)'

  chart.setOption(
    {
      tooltip: { trigger: 'axis' },
      legend: {
        top: 6,
        data: ['历史实测', primaryLabel, '指数平滑基线 (EWMA)']
      },
      grid: { left: 52, right: 26, top: 48, bottom: 32 },
      xAxis: { type: 'category', data: xLabels, boundaryGap: false },
      yAxis: { type: 'value', name: '辆/h' },
      series: [
        {
          name: '历史实测',
          type: 'line',
          data: histSeries,
          smooth: true,
          lineStyle: { width: 2.5, color: '#0f172a' },
          itemStyle: { color: '#0f172a' }
        },
        {
          name: primaryLabel,
          type: 'line',
          data: mlpSeries,
          smooth: true,
          lineStyle: { width: 2.6, type: 'dashed', color: '#2563eb' },
          itemStyle: { color: '#2563eb' },
          markLine: {
            silent: true,
            lineStyle: { color: '#dc2626', type: 'dashed', width: 1.8 },
            label: { position: 'insideEndTop', formatter: '警戒阈值 {c}', color: '#dc2626' },
            data: [{ yAxis: data.threshold, name: '拥堵警戒阈值' }]
          }
        },
        {
          name: '指数平滑基线 (EWMA)',
          type: 'line',
          data: ewmaSeries,
          smooth: true,
          lineStyle: { width: 2.2, type: 'dotted', color: '#f59e0b' },
          itemStyle: { color: '#f59e0b' }
        }
      ]
    },
    true
  )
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
  window.addEventListener('resize', handleResize)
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

onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  chart?.dispose()
})
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.header-tags { display: flex; align-items: center; gap: 6px; }
.header-sub { font-size: 12px; color: #64748b; font-weight: 400; }
.metric-label-cell { display: inline-flex; align-items: center; gap: 4px; font-weight: 600; }
.tip-icon { color: #94a3b8; cursor: help; font-size: 14px; }
.tip-icon:hover { color: #2563eb; }
.best-val { color: #059669; font-weight: 700; }
.tie-text { font-size: 12px; color: #64748b; }
.peak-box { display: flex; flex-direction: column; gap: 8px; margin-top: 12px; font-size: 13px; }
.m-item {
  display: flex;
  justify-content: space-between;
  padding: 8px 10px;
  background: #f8fafc;
  border-radius: 8px;
}
.alert-title-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.dispatch-bar { margin-top: 12px; display: flex; justify-content: flex-end; gap: 10px; }
</style>
