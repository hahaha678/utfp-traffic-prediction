<template>
  <el-drawer
    :model-value="modelValue"
    direction="rtl"
    size="860px"
    :destroy-on-close="false"
    :class="['system-monitor-drawer', isDark ? 'is-dark' : 'is-light']"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="drawer-header">
        <div class="drawer-title-group">
          <span :class="['live-dot', autoRefresh ? 'is-polling' : '']"></span>
          <div>
            <div class="drawer-title">系统运行态可观测性监控</div>
            <div class="drawer-subtitle">
              JVM · HTTP 延迟 · 缓存与中间件 · 受管线程池 · 削峰管道 · 慢接口追踪
            </div>
          </div>
        </div>
        <div class="drawer-controls">
          <label class="poll-switch-wrap">
            <span class="poll-label">5s 自动轮询</span>
            <el-switch v-model="autoRefresh" size="small" />
          </label>
          <el-button
            size="small"
            type="primary"
            plain
            :loading="loading"
            @click="fetchObservability({ manual: true })"
          >
            刷新
          </el-button>
        </div>
      </div>
    </template>

    <div :class="['monitor-body', isDark ? 'is-dark' : 'is-light']">
      <el-alert
        v-if="errorMsg"
        :title="errorMsg"
        type="error"
        show-icon
        :closable="false"
        class="monitor-alert"
      >
        <template #default>
          <div class="error-retry-row">
            <span>
              {{
                obsData
                  ? '当前展示上一次成功采样的快照数据，可点击重试。'
                  : '无法获取后端运行态指标，请检查服务连接后重试。'
              }}
            </span>
            <el-button
              size="small"
              type="danger"
              plain
              @click="fetchObservability({ manual: true })"
            >
              立即重试
            </el-button>
          </div>
        </template>
      </el-alert>

      <div v-if="!obsData && loading" class="loading-skeleton">
        <el-skeleton :rows="10" animated />
      </div>

      <el-empty v-else-if="!obsData && !loading" description="暂无可观测性监控数据">
        <el-button type="primary" size="small" @click="fetchObservability({ manual: true })">
          重新加载
        </el-button>
      </el-empty>

      <template v-else-if="obsData">
        <JvmMetricsCard
          :trace-id="obsData.traceId || ''"
          :timestamp="obsData.timestamp || ''"
          :http-metrics="httpMetrics"
          :jvm-metrics="jvmMetrics"
          :is-dark="isDark"
        />
        <CacheAndCircuitCard :middleware="mwMetrics" :is-dark="isDark" />
        <ThreadPoolMonitorTable :thread-pools="mwMetrics.threadPools || {}" :is-dark="isDark" />
        <IngestQueueCard :ingest="ingestMetrics" :is-dark="isDark" />
        <SlowRequestTable
          :slow-requests="slowRequests"
          :threshold-ms="Number(httpMetrics.slowRequestThresholdMs ?? 500)"
          :is-dark="isDark"
        />
      </template>
    </div>
  </el-drawer>
</template>

<script setup>
import { computed, onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { usePolling } from '../composables/usePolling'
import JvmMetricsCard from './monitor/JvmMetricsCard.vue'
import CacheAndCircuitCard from './monitor/CacheAndCircuitCard.vue'
import ThreadPoolMonitorTable from './monitor/ThreadPoolMonitorTable.vue'
import IngestQueueCard from './monitor/IngestQueueCard.vue'
import SlowRequestTable from './monitor/SlowRequestTable.vue'
import './monitor/monitor-shared.css'

const props = defineProps({
  modelValue: {
    type: Boolean,
    default: false
  },
  isDark: {
    type: Boolean,
    default: false
  }
})

const emit = defineEmits(['update:modelValue'])

const POLL_INTERVAL_MS = 5000

const obsData = ref(null)
const loading = ref(false)
const errorMsg = ref('')
const autoRefresh = ref(true)

let isFetching = false
let isUnmounted = false

const jvmMetrics = computed(() => obsData.value?.jvm || {})
const httpMetrics = computed(() => obsData.value?.http || {})
const mwMetrics = computed(() => obsData.value?.middleware || {})
const ingestMetrics = computed(() => obsData.value?.ingest || {})
const slowRequests = computed(() =>
  Array.isArray(obsData.value?.slowRequests) ? obsData.value.slowRequests : []
)

async function fetchObservability({ manual = false } = {}) {
  if (isUnmounted || isFetching) return
  isFetching = true
  loading.value = true
  try {
    const data = await http.get('/system/observability', { suppressErrorToast: true })
    if (isUnmounted) return
    if (data && typeof data === 'object') {
      obsData.value = data
      errorMsg.value = ''
    } else {
      errorMsg.value = '监控接口返回数据格式异常'
    }
  } catch (err) {
    if (isUnmounted) return
    const status = err?.response?.status
    const traceId = err?.response?.headers?.['x-trace-id'] || err?.response?.data?.traceId
    const baseMsg = err?.response?.data?.message || err?.message || '获取运行监控数据失败'
    const tracePart = (!status || status >= 500) && traceId ? ` (TraceId: ${traceId})` : ''
    errorMsg.value = `${baseMsg}${tracePart}`
    if (manual) {
      ElMessage.error(errorMsg.value)
    }
  } finally {
    isFetching = false
    if (!isUnmounted) {
      loading.value = false
    }
  }
}

const { start: startPolling, stop: stopPolling } = usePolling(
  () => {
    if (!props.modelValue || isUnmounted) {
      stopPolling()
      return
    }
    return fetchObservability({ manual: false })
  },
  POLL_INTERVAL_MS,
  { immediate: false, pauseWhenHidden: true }
)

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) {
      fetchObservability({ manual: false })
      if (autoRefresh.value) {
        startPolling()
      }
    } else {
      stopPolling()
    }
  },
  { immediate: true }
)

watch(autoRefresh, (enabled) => {
  if (enabled && props.modelValue) {
    startPolling()
  } else {
    stopPolling()
  }
})

onUnmounted(() => {
  isUnmounted = true
  stopPolling()
})
</script>
