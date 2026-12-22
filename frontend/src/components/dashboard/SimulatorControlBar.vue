<template>
  <div :class="['sim-bar', isDark ? 'is-dark' : 'is-light']">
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
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../../api/http'
import { formatVirtualHm } from './dashboardHelpers'

const props = defineProps({
  simStatus: {
    type: Object,
    required: true
  },
  syncVersion: {
    type: Number,
    default: 0
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const emit = defineEmits(['status-change', 'refresh-requested'])

const simInterval = ref(5)
const simGenerateAlerts = ref(true)
const simToggleLoading = ref(false)
const simStepLoading = ref(false)
const simResetLoading = ref(false)

function syncControlsFromStatus(data) {
  if (!data || typeof data !== 'object') return
  const nextInterval = Number(data.intervalSeconds)
  if (Number.isFinite(nextInterval) && nextInterval >= 2 && nextInterval <= 60) {
    simInterval.value = nextInterval
  }
  if (typeof data.generateAlerts === 'boolean') {
    simGenerateAlerts.value = data.generateAlerts
  }
}

watch(
  () => [props.syncVersion, props.simStatus],
  ([newVer, nextStatus], [oldVer] = []) => {
    if (!nextStatus) return
    if (newVer !== oldVer || nextStatus.running) {
      syncControlsFromStatus(nextStatus)
    }
  },
  { immediate: true }
)

const virtualTimeHm = computed(() => formatVirtualHm(props.simStatus.lastVirtualTime))

const canResetSim = computed(
  () =>
    (Number(props.simStatus.trackedSimulatedRecords) || 0) > 0 ||
    (Number(props.simStatus.trackedSimulatedAlerts) || 0) > 0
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
  const s = props.simStatus
  const vTime = s.lastVirtualTime
    ? String(s.lastVirtualTime).replace('T', ' ').slice(0, 19)
    : '未推进'
  if (s.running) {
    return `实时采集引擎运行中（每 ${s.intervalSeconds} 秒推进 +15min，已执行 ${s.ticksExecuted}/${s.maxTicks} 轮，最新虚拟时刻 ${vTime}）`
  }
  return `当前为静态快照模式（最新虚拟时刻 ${vTime}，已追踪模拟记录 ${s.trackedSimulatedRecords || 0} 条、模拟预警 ${s.trackedSimulatedAlerts || 0} 条）`
})

async function toggleSimulator() {
  simToggleLoading.value = true
  try {
    if (props.simStatus.running) {
      const data = await http.post('/simulator/stop')
      emit('status-change', { data, syncControls: false })
      ElMessage.info('已暂停实时模拟采集')
    } else {
      const data = await http.post('/simulator/start', {
        intervalSeconds: simInterval.value,
        generateAlerts: simGenerateAlerts.value
      })
      syncControlsFromStatus(data)
      emit('status-change', { data, syncControls: true })
      const sec = data?.intervalSeconds ?? simInterval.value
      ElMessage.success(`已启动实时模拟采集（每 ${sec} 秒推进 +15min）`)
    }
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simToggleLoading.value = false
  }
}

async function onIntervalChange(val) {
  if (!props.simStatus.running) return
  const prev = props.simStatus.intervalSeconds
  simToggleLoading.value = true
  try {
    const data = await http.post('/simulator/start', {
      intervalSeconds: val,
      generateAlerts: simGenerateAlerts.value
    })
    syncControlsFromStatus(data)
    emit('status-change', { data, syncControls: true })
    const sec = data?.intervalSeconds ?? val
    ElMessage.success(`采集间隔已实时生效：每 ${sec} 秒`)
  } catch {
    simInterval.value = prev
  } finally {
    simToggleLoading.value = false
  }
}

async function onGenerateAlertsChange(val) {
  if (!props.simStatus.running) return
  const prev = props.simStatus.generateAlerts
  simToggleLoading.value = true
  try {
    const data = await http.post('/simulator/start', {
      intervalSeconds: simInterval.value,
      generateAlerts: val
    })
    syncControlsFromStatus(data)
    emit('status-change', { data, syncControls: true })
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
      emit('status-change', { data: res.status, syncControls: false })
    }
    const hm = formatVirtualHm(
      res?.virtualTime || res?.status?.lastVirtualTime || props.simStatus.lastVirtualTime
    )
    const recCount = Number(res?.recordsInserted) || 0
    const alertCount = Number(res?.alertsCreated) || 0
    const alertPart = alertCount > 0 ? `，触发 ${alertCount} 条预警` : ''
    ElMessage.success(`单步推进至 ${hm}：新增 ${recCount} 条监测数据${alertPart}`)
    emit('refresh-requested')
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simStepLoading.value = false
  }
}

async function resetSimulator() {
  if (!canResetSim.value) return
  const rec = Number(props.simStatus.trackedSimulatedRecords) || 0
  const alerts = Number(props.simStatus.trackedSimulatedAlerts) || 0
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
      emit('status-change', { data: res.status, syncControls: false })
    }
    const deletedRecords = Number(res?.deletedRecords) || 0
    const deletedAlerts = Number(res?.deletedAlerts) || 0
    ElMessage.success(`清理完成：已移除 ${deletedRecords} 条模拟记录、${deletedAlerts} 条模拟预警`)
    emit('refresh-requested')
  } catch {
    // http 拦截器已弹出错误提示
  } finally {
    simResetLoading.value = false
  }
}
</script>

<style scoped>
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
  transition:
    background-color 0.2s,
    border-color 0.2s;
}
.sim-bar.is-dark {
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
.sim-bar.is-dark .sim-status-pill.is-running {
  color: #4ade80;
  background: rgba(34, 197, 94, 0.14);
  border-color: rgba(34, 197, 94, 0.42);
}
.sim-status-pill.is-stopped {
  color: #475569;
  background: #f1f5f9;
  border-color: #cbd5e1;
}
.sim-bar.is-dark .sim-status-pill.is-stopped {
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
.sim-bar.is-dark .sim-status-dot {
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
.sim-bar.is-dark .sim-tracked-meta {
  color: #94a3b8;
}
.sim-bar.is-dark .sim-tracked-meta b {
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
.sim-bar.is-dark .sim-control-label {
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
.sim-bar.is-dark :deep(.sim-interval-select .el-select__wrapper) {
  background-color: #1e293b;
  box-shadow: 0 0 0 1px #334155 inset;
}
.sim-bar.is-dark :deep(.sim-interval-select .el-select__selected-item),
.sim-bar.is-dark :deep(.sim-interval-select .el-select__placeholder),
.sim-bar.is-dark :deep(.sim-interval-select .el-select__caret) {
  color: #e2e8f0;
}
.sim-bar.is-dark :deep(.sim-step-btn) {
  background-color: #1e293b;
  border-color: #334155;
  color: #e2e8f0;
}
.sim-bar.is-dark :deep(.sim-step-btn:hover:not(.is-disabled)) {
  background-color: #273549;
  border-color: #38bdf8;
  color: #f8fafc;
}
.sim-bar.is-dark :deep(.sim-step-btn.is-disabled) {
  background-color: #162033;
  border-color: #1e293b;
  color: #64748b;
}
.sim-bar.is-dark :deep(.sim-reset-btn.is-plain) {
  background-color: rgba(239, 68, 68, 0.12);
  border-color: rgba(248, 113, 113, 0.45);
  color: #fca5a5;
}
.sim-bar.is-dark :deep(.sim-reset-btn.is-plain:hover:not(.is-disabled)) {
  background-color: #ef4444;
  border-color: #ef4444;
  color: #ffffff;
}
.sim-bar.is-dark :deep(.sim-reset-btn.is-plain.is-disabled) {
  background-color: #162033;
  border-color: #1e293b;
  color: #64748b;
}
</style>
