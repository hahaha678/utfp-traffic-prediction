<template>
  <el-card shadow="never" v-if="alert">
    <template #header>
      <div class="between">
        <div class="card-title">
          <strong>{{ alert.stationName }} — DeepSeek AI 调度副驾驶</strong>
          <el-tag
            v-if="alert.severity != null"
            size="small"
            :type="severityType(alert.severity)"
            effect="plain"
          >
            {{ severityLabel(alert.severity) }}
          </el-tag>
        </div>
        <el-tag v-if="aiMode" size="small" :type="aiMode === 'deepseek' ? 'primary' : 'warning'">
          {{ aiMode === 'deepseek' ? 'DeepSeek 在线流式生成' : '本地规则引擎降级兜底' }}
        </el-tag>
      </div>
    </template>

    <el-alert :title="alert.message" type="warning" :closable="false" style="margin-bottom: 12px" />

    <div v-if="alert.status === 1" class="handled-info">
      <div class="info-item">
        <span class="info-label">处置人</span>
        <strong>{{ alert.handlerName || `用户 #${alert.handlerId || '-'}` }}</strong>
      </div>
      <div class="info-item">
        <span class="info-label">处置时间</span>
        <strong>{{ formatDateTime(alert.handledAt) }}</strong>
      </div>
      <div class="info-item">
        <span class="info-label">工单状态</span>
        <el-tag size="small" type="success">已完结</el-tag>
      </div>
    </div>

    <div class="ai-actions">
      <el-button v-if="!streaming" type="primary" @click="generateAdvice">
        {{ aiText ? '重新生成' : '生成疏导预案' }}
      </el-button>
      <el-button v-else type="danger" plain @click="stopStreaming">
        停止生成
      </el-button>
      <el-button :disabled="!aiText || streaming" @click="handleNote = aiText">
        一键采纳填入处置单
      </el-button>
      <span v-if="streaming" class="streaming-hint">正在流式输出疏导建议…</span>
    </div>

    <div class="ai-box">{{ aiText || '点击上方按钮流式生成拥堵成因分析与信号灯/警力疏导预案…' }}</div>

    <!-- Spring AI 多轮追问面板 -->
    <div class="followup-panel">
      <div class="between" style="margin-bottom: 8px">
        <strong style="font-size: 13px">💬 AI 调度副驾驶多轮追问（Spring AI @Tool 实时查库）</strong>
        <div class="quick-q">
          <el-button size="small" text bg @click="askFollowUp('如果延长主方向绿灯 15 秒，对相交方向有什么影响？')">
            绿灯配时影响?
          </el-button>
          <el-button size="small" text bg @click="askFollowUp('周边同区哪些路段畅通，建议如何诱导绕行？')">
            周边绕行分流?
          </el-button>
        </div>
      </div>
      <div v-if="chatTurns.length" class="chat-history">
        <div v-for="(t, idx) in chatTurns" :key="idx" class="chat-turn">
          <div class="chat-q"><strong>调度员：</strong>{{ t.user }}</div>
          <div class="chat-a"><strong>AI 副驾驶：</strong>{{ t.assistant }}</div>
        </div>
      </div>
      <div class="chat-input-row">
        <el-input
          v-model="chatQuestion"
          placeholder="继续向 DeepSeek AI 追问该路口的配时、绕行或警力建议..."
          :disabled="chatStreaming"
          @keyup.enter="askFollowUp()"
        />
        <el-button v-if="!chatStreaming" type="primary" @click="askFollowUp()">发送追问</el-button>
        <el-button v-else type="danger" plain @click="stopChatStreaming">停止</el-button>
      </div>
    </div>

    <el-form label-position="top" style="margin-top: 14px">
      <el-form-item label="人工审核与最终处置记录">
        <el-input
          v-model="handleNote"
          type="textarea"
          :rows="3"
          :readonly="alert.status === 1"
          placeholder="请输入最终调度处置措施..."
        />
      </el-form-item>
      <el-button
        type="success"
        :disabled="alert.status === 1"
        :loading="submitting"
        @click="submitHandle"
      >
        {{ alert.status === 1 ? '工单已完结' : '提交处置并完结工单' }}
      </el-button>
    </el-form>
  </el-card>
  <el-card shadow="never" v-else>
    <el-empty description="请选择左侧预警工单查看详情与 AI 疏导建议" />
  </el-card>
</template>

<script setup>
import { onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'
import { useAlertSse } from '../../composables/useAlertSse'
import { formatDateTime } from '../../utils/metrics'

const props = defineProps({
  alert: {
    type: Object,
    default: null
  }
})

const emit = defineEmits(['handled', 'conflict', 'advice-generated'])

const idempotencyKey = ref('')
const aiText = ref('')
const aiMode = ref('')
const handleNote = ref('')
const submitting = ref(false)
const chatQuestion = ref('')
const chatTurns = ref([])

const { streaming, start: startAdviceStream, abort: abortCurrentStream } = useAlertSse()
const { streaming: chatStreaming, start: startChatStream, abort: abortChatStream } = useAlertSse()

function generateIdempotencyKey() {
  try {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
      return crypto.randomUUID()
    }
    if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
      const bytes = new Uint8Array(16)
      crypto.getRandomValues(bytes)
      bytes[6] = (bytes[6] & 0x0f) | 0x40
      bytes[8] = (bytes[8] & 0x3f) | 0x80
      const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
      return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
    }
  } catch {
    // fallback below
  }
  return `idem-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

function severityLabel(severity) {
  const n = Number(severity)
  if (n === 2) return '严重'
  if (n === 1) return '一般'
  return String(severity ?? '一般')
}

function severityType(severity) {
  const n = Number(severity)
  if (n === 2) return 'danger'
  if (n === 1) return 'warning'
  return 'info'
}

function stopStreaming() {
  abortCurrentStream()
  ElMessage.info('已停止生成')
}

function stopChatStreaming() {
  abortChatStream()
  ElMessage.info('已停止追问生成')
}

async function loadChatHistory(alertId) {
  try {
    const data = await http.get(`/alerts/${alertId}/ai-chat/history`)
    if (props.alert?.id !== alertId) return
    chatTurns.value = Array.isArray(data) ? data : []
  } catch {
    if (props.alert?.id !== alertId) return
    chatTurns.value = []
  }
}

async function askFollowUp(presetText) {
  if (!props.alert) return
  const q = (typeof presetText === 'string' ? presetText : chatQuestion.value).trim()
  if (!q) {
    ElMessage.warning('请输入要追问的问题')
    return
  }

  const targetAlertId = props.alert.id
  chatQuestion.value = ''
  const turn = { user: q, assistant: '' }
  chatTurns.value.push(turn)
  const reactiveTurn = chatTurns.value[chatTurns.value.length - 1]

  await startChatStream({
    url: `/api/v1/alerts/${targetAlertId}/ai-chat`,
    body: { question: q },
    errorMessage: '追问请求失败',
    onMeta: (payload) => {
      if (payload?.mode) aiMode.value = payload.mode
    },
    onChunk: (content) => {
      reactiveTurn.assistant += content
    },
    onAbort: () => {
      if (!reactiveTurn.assistant) reactiveTurn.assistant = '（已中断生成）'
    },
    onError: (err) => {
      reactiveTurn.assistant = reactiveTurn.assistant || `请求失败：${err.message}`
    }
  })
}

async function generateAdvice() {
  if (!props.alert) return
  const targetAlertId = props.alert.id

  aiText.value = ''
  aiMode.value = ''

  const res = await startAdviceStream({
    url: `/api/v1/alerts/${targetAlertId}/ai-advice`,
    errorMessage: 'SSE 连接失败',
    onMeta: (payload) => {
      if (payload?.mode) aiMode.value = payload.mode
    },
    onChunk: (content) => {
      aiText.value += content
    },
    onError: (err) => {
      ElMessage.error(err.message || '生成预案失败')
    }
  })

  if (res.completed) {
    emit('advice-generated', { alertId: targetAlertId, aiAdvice: aiText.value })
    ElMessage.success('AI 疏导预案生成完成')
  }
}

async function submitHandle() {
  if (!props.alert) return
  if (!handleNote.value.trim()) {
    ElMessage.warning('请填写处置记录')
    return
  }
  if (!idempotencyKey.value) {
    idempotencyKey.value = generateIdempotencyKey()
  }
  submitting.value = true
  try {
    const payload = {
      handleNote: handleNote.value,
      version: props.alert.version ?? 0
    }
    await http.put(`/alerts/${props.alert.id}/handle`, payload, {
      headers: {
        'X-Idempotency-Key': idempotencyKey.value
      }
    })
    ElMessage.success('工单已处置完结')
    idempotencyKey.value = generateIdempotencyKey()
    emit('handled')
  } catch (err) {
    const status = err?.response?.status ?? err?.status ?? err?.code
    if (status === 409) {
      // http.js 拦截器已统一弹出 409 冲突提示，此处仅重置幂等键并通知父组件刷新工单列表，避免重复弹窗
      idempotencyKey.value = generateIdempotencyKey()
      emit('conflict')
    }
  } finally {
    submitting.value = false
  }
}

watch(
  () => props.alert,
  (next, prev) => {
    if (!next) {
      abortCurrentStream()
      abortChatStream()
      idempotencyKey.value = ''
      aiText.value = ''
      handleNote.value = ''
      aiMode.value = ''
      chatQuestion.value = ''
      chatTurns.value = []
      return
    }

    const switched = !prev || prev.id !== next.id
    if (switched) {
      abortCurrentStream()
      abortChatStream()
      idempotencyKey.value = generateIdempotencyKey()
      aiText.value = next.aiAdvice || ''
      handleNote.value = next.handleNote || ''
      aiMode.value = ''
      chatQuestion.value = ''
      loadChatHistory(next.id)
    } else {
      if (next.status === 1) {
        handleNote.value = next.handleNote || ''
      }
      if (next.aiAdvice && !aiText.value) {
        aiText.value = next.aiAdvice
      }
      if (next.version !== prev.version || next.status !== prev.status) {
        idempotencyKey.value = generateIdempotencyKey()
      }
    }
  },
  { immediate: true }
)

onUnmounted(() => {
  abortCurrentStream()
  abortChatStream()
})
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.card-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.handled-info {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
  padding: 10px 14px;
  margin-bottom: 12px;
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  border-radius: 8px;
  font-size: 13px;
}
.info-item { display: flex; align-items: center; gap: 8px; }
.info-label { color: #64748b; }
.ai-actions { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }
.streaming-hint { font-size: 12px; color: #2563eb; }
.ai-box {
  min-height: 150px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 12px;
  white-space: pre-line;
  font-size: 13px;
  line-height: 1.7;
}
.followup-panel {
  margin-top: 14px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid #dbeafe;
  background: #f8fbff;
}
.quick-q { display: flex; gap: 6px; flex-wrap: wrap; }
.chat-history {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 200px;
  overflow-y: auto;
  margin-bottom: 10px;
}
.chat-turn {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 8px 10px;
  font-size: 12.5px;
  line-height: 1.6;
}
.chat-q { color: #1e293b; margin-bottom: 4px; }
.chat-a { color: #334155; white-space: pre-line; }
.chat-input-row { display: flex; gap: 8px; }
</style>
