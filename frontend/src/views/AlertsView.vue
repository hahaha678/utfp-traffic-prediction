<template>
  <el-row :gutter="16">
    <el-col :xs="24" :lg="10">
      <el-card shadow="never">
        <template #header>
          <div class="between">
            <strong>拥堵预警工单列表</strong>
            <div class="header-actions">
              <el-radio-group v-model="statusFilter" size="small" @change="onStatusFilterChange">
                <el-radio-button :value="null">全部</el-radio-button>
                <el-radio-button :value="0">待处理</el-radio-button>
                <el-radio-button :value="1">已处理</el-radio-button>
              </el-radio-group>
              <el-button size="small" :loading="exportingAlerts" @click="exportAlertsReport">
                导出预警报表
              </el-button>
            </div>
          </div>
        </template>
        <div v-if="alerts.length" class="alert-list">
          <div
            v-for="a in alerts"
            :key="a.id"
            :class="['alert-card', selected?.id === a.id ? 'active' : '']"
            @click="selectAlert(a)"
          >
            <div class="between">
              <div class="card-title">
                <strong>{{ a.stationName }}</strong>
                <span v-if="a.district" class="district-badge">{{ a.district }}</span>
              </div>
              <el-tag size="small" :type="a.status === 0 ? 'danger' : 'success'">
                {{ a.status === 0 ? '待处理' : '已处理' }}
              </el-tag>
            </div>
            <p class="msg">{{ a.message }}</p>
            <div class="sub between">
              <span>{{ a.alertType === 'PREDICTED' ? '预测前瞻预警' : '实时拥堵预警' }} · {{ formatTime(a.createdAt) }}</span>
              <span v-if="a.status === 1 && a.handlerName" class="handler-mini">
                处置：{{ a.handlerName }}
              </span>
            </div>
          </div>
        </div>
        <el-empty v-else description="当前筛选条件下暂无预警工单" />
        <div v-if="total > 0" class="pager-wrap">
          <el-pagination
            v-model:current-page="page"
            :page-size="pageSize"
            :total="total"
            size="small"
            background
            layout="total, prev, pager, next"
            @current-change="loadAlerts"
          />
        </div>
      </el-card>
    </el-col>

    <el-col :xs="24" :lg="14">
      <el-card shadow="never" v-if="selected">
        <template #header>
          <div class="between">
            <div class="card-title">
              <strong>{{ selected.stationName }} — DeepSeek AI 调度副驾驶</strong>
              <el-tag v-if="selected.severity != null" size="small" :type="severityType(selected.severity)" effect="plain">
                {{ severityLabel(selected.severity) }}
              </el-tag>
            </div>
            <el-tag v-if="aiMode" size="small" :type="aiMode === 'deepseek' ? 'primary' : 'warning'">
              {{ aiMode === 'deepseek' ? 'DeepSeek 在线流式生成' : '本地规则引擎降级兜底' }}
            </el-tag>
          </div>
        </template>

        <el-alert :title="selected.message" type="warning" :closable="false" style="margin-bottom: 12px" />

        <div v-if="selected.status === 1" class="handled-info">
          <div class="info-item">
            <span class="info-label">处置人</span>
            <strong>{{ selected.handlerName || `用户 #${selected.handlerId || '-'}` }}</strong>
          </div>
          <div class="info-item">
            <span class="info-label">处置时间</span>
            <strong>{{ formatTime(selected.handledAt) }}</strong>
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
              :readonly="selected.status === 1"
              placeholder="请输入最终调度处置措施..."
            />
          </el-form-item>
          <el-button
            type="success"
            :disabled="selected.status === 1"
            :loading="submitting"
            @click="submitHandle"
          >
            {{ selected.status === 1 ? '工单已完结' : '提交处置并完结工单' }}
          </el-button>
        </el-form>
      </el-card>
      <el-card shadow="never" v-else>
        <el-empty description="请选择左侧预警工单查看详情与 AI 疏导建议" />
      </el-card>
    </el-col>
  </el-row>
</template>

<script setup>
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'

const route = useRoute()

const alerts = ref([])
const statusFilter = ref(null)
const page = ref(1)
const pageSize = ref(10)
const total = ref(0)
const selected = ref(null)
const idempotencyKey = ref('')
const aiText = ref('')
const aiMode = ref('')
const handleNote = ref('')
const streaming = ref(false)
const submitting = ref(false)
const exportingAlerts = ref(false)
const chatQuestion = ref('')
const chatStreaming = ref(false)
const chatTurns = ref([])

let abortController = null
let chatAbortController = null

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

function formatTime(val) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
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

function abortCurrentStream() {
  if (abortController) {
    abortController.abort()
    abortController = null
  }
  streaming.value = false
}

function abortChatStream() {
  if (chatAbortController) {
    chatAbortController.abort()
    chatAbortController = null
  }
  chatStreaming.value = false
}

function stopStreaming() {
  abortCurrentStream()
  ElMessage.info('已停止生成')
}

function stopChatStreaming() {
  abortChatStream()
  ElMessage.info('已停止追问生成')
}

function onStatusFilterChange() {
  page.value = 1
  loadAlerts()
}

async function exportAlertsReport() {
  exportingAlerts.value = true
  try {
    const token = localStorage.getItem('utfp_token') || ''
    const query = statusFilter.value !== null ? `?status=${encodeURIComponent(statusFilter.value)}` : ''
    const resp = await fetch(`/api/v1/reports/alerts-export${query}`, {
      headers: { Authorization: `Bearer ${token}` }
    })
    if (!resp.ok) {
      throw new Error(`预警报表导出失败 (${resp.status})`)
    }
    const blob = await resp.blob()
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'alerts_report.csv'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('预警统计报表导出成功')
  } catch (e) {
    ElMessage.error(e.message || '预警统计报表导出失败')
  } finally {
    exportingAlerts.value = false
  }
}

function pickInitialAlert(list) {
  if (!list.length) return null
  const queryStationId = route.query.stationId ? Number(route.query.stationId) : null
  if (queryStationId) {
    const pendingMatch = list.find((a) => Number(a.stationId) === queryStationId && a.status === 0)
    if (pendingMatch) return pendingMatch
    const anyMatch = list.find((a) => Number(a.stationId) === queryStationId)
    if (anyMatch) return anyMatch
  }
  if (selected.value) {
    const existing = list.find((a) => a.id === selected.value.id)
    if (existing) return existing
  }
  return list[0]
}

async function loadAlerts() {
  const params = {
    page: page.value,
    size: pageSize.value
  }
  if (statusFilter.value !== null) {
    params.status = statusFilter.value
  }
  const data = await http.get('/alerts', { params })
  if (Array.isArray(data)) {
    alerts.value = data
    total.value = data.length
  } else {
    alerts.value = Array.isArray(data?.records) ? data.records : []
    total.value = Number(data?.total ?? alerts.value.length)
  }
  const target = pickInitialAlert(alerts.value)
  if (target) {
    if (!selected.value || selected.value.id !== target.id) {
      selectAlert(target)
    } else {
      const prevVersion = selected.value.version
      const prevStatus = selected.value.status
      selected.value = target
      if (target.status === 1) {
        handleNote.value = target.handleNote || ''
      }
      if (target.aiAdvice && !aiText.value) {
        aiText.value = target.aiAdvice
      }
      if (target.version !== prevVersion || target.status !== prevStatus) {
        idempotencyKey.value = generateIdempotencyKey()
      }
    }
  } else {
    abortCurrentStream()
    abortChatStream()
    selected.value = null
    idempotencyKey.value = ''
  }
}

function selectAlert(a) {
  const switched = selected.value?.id !== a.id
  if (switched) {
    abortCurrentStream()
    abortChatStream()
  }
  if (switched || !idempotencyKey.value) {
    idempotencyKey.value = generateIdempotencyKey()
  }
  selected.value = a
  aiText.value = a.aiAdvice || ''
  handleNote.value = a.handleNote || ''
  aiMode.value = ''
  loadChatHistory(a.id)
}

async function loadChatHistory(alertId) {
  try {
    const data = await http.get(`/alerts/${alertId}/ai-chat/history`)
    chatTurns.value = Array.isArray(data) ? data : []
  } catch {
    chatTurns.value = []
  }
}

async function askFollowUp(presetText) {
  if (!selected.value) return
  const q = (typeof presetText === 'string' ? presetText : chatQuestion.value).trim()
  if (!q) {
    ElMessage.warning('请输入要追问的问题')
    return
  }
  abortChatStream()
  const controller = new AbortController()
  chatAbortController = controller

  chatQuestion.value = ''
  chatStreaming.value = true
  const turn = { user: q, assistant: '' }
  chatTurns.value.push(turn)
  const reactiveTurn = chatTurns.value[chatTurns.value.length - 1]

  try {
    const token = localStorage.getItem('utfp_token')
    const resp = await fetch(`/api/v1/alerts/${selected.value.id}/ai-chat`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${token}`,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ question: q }),
      signal: controller.signal
    })
    if (!resp.ok || !resp.body) throw new Error('追问请求失败')
    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    const processBlock = (block) => {
      if (!block.trim()) return
      let ev = 'message'
      let dataLine = ''
      for (const rawLine of block.split(/\r?\n/)) {
        if (rawLine.startsWith('event:')) ev = rawLine.slice(6).trim()
        if (rawLine.startsWith('data:')) dataLine += rawLine.slice(5).trim()
      }
      if (!dataLine) return
      const payload = JSON.parse(dataLine)
      if (ev === 'meta') aiMode.value = payload.mode
      if (ev === 'chunk') reactiveTurn.assistant += payload.content
    }
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const blocks = buffer.split(/\r?\n\r?\n/)
      buffer = blocks.pop() || ''
      for (const block of blocks) processBlock(block)
    }
    if (buffer.trim()) processBlock(buffer)
  } catch (e) {
    if (e?.name === 'AbortError') {
      if (!reactiveTurn.assistant) reactiveTurn.assistant = '（已中断生成）'
      return
    }
    reactiveTurn.assistant = reactiveTurn.assistant || `请求失败：${e.message}`
  } finally {
    if (chatAbortController === controller) {
      chatAbortController = null
      chatStreaming.value = false
    }
  }
}

async function generateAdvice() {
  if (!selected.value) return
  abortCurrentStream()

  const controller = new AbortController()
  abortController = controller
  const targetAlert = selected.value

  streaming.value = true
  aiText.value = ''
  aiMode.value = ''
  let completed = false

  try {
    const token = localStorage.getItem('utfp_token')
    const resp = await fetch(`/api/v1/alerts/${targetAlert.id}/ai-advice`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
      signal: controller.signal
    })
    if (!resp.ok || !resp.body) throw new Error('SSE 连接失败')

    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''

    const processBlock = (block) => {
      if (!block.trim()) return
      let ev = 'message'
      let dataLine = ''
      for (const rawLine of block.split(/\r?\n/)) {
        if (rawLine.startsWith('event:')) ev = rawLine.slice(6).trim()
        if (rawLine.startsWith('data:')) dataLine += rawLine.slice(5).trim()
      }
      if (!dataLine) return
      const payload = JSON.parse(dataLine)
      if (ev === 'meta') aiMode.value = payload.mode
      if (ev === 'chunk') aiText.value += payload.content
    }

    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const blocks = buffer.split(/\r?\n\r?\n/)
      buffer = blocks.pop() || ''
      for (const block of blocks) {
        processBlock(block)
      }
    }
    if (buffer.trim()) {
      processBlock(buffer)
    }
    completed = true
    targetAlert.aiAdvice = aiText.value
    ElMessage.success('AI 疏导预案生成完成')
  } catch (e) {
    if (e?.name === 'AbortError') {
      return
    }
    ElMessage.error(e.message || '生成预案失败')
  } finally {
    if (abortController === controller) {
      abortController = null
      streaming.value = false
    } else if (!completed) {
      // switched to another ticket
    }
  }
}

async function submitHandle() {
  if (!selected.value) return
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
      version: selected.value.version ?? 0
    }
    await http.put(`/alerts/${selected.value.id}/handle`, payload, {
      headers: {
        'X-Idempotency-Key': idempotencyKey.value
      }
    })
    ElMessage.success('工单已处置完结')
    idempotencyKey.value = generateIdempotencyKey()
    await loadAlerts()
  } catch (err) {
    const status = err?.response?.status ?? err?.status ?? err?.code
    if (status === 409) {
      // http.js 拦截器已统一弹出 409 冲突提示，此处仅重置幂等键并刷新工单列表，避免重复弹窗
      idempotencyKey.value = generateIdempotencyKey()
      await loadAlerts().catch(() => {})
    }
  } finally {
    submitting.value = false
  }
}

watch(
  () => route.query.stationId,
  (val) => {
    if (!val || !alerts.value.length) return
    const stationId = Number(val)
    const match =
      alerts.value.find((a) => Number(a.stationId) === stationId && a.status === 0) ||
      alerts.value.find((a) => Number(a.stationId) === stationId)
    if (match) selectAlert(match)
  }
)

function onWsAlertEvent() {
  loadAlerts()
}

onMounted(() => {
  loadAlerts()
  window.addEventListener('utfp-alert-event', onWsAlertEvent)
})
onUnmounted(() => {
  abortCurrentStream()
  abortChatStream()
  window.removeEventListener('utfp-alert-event', onWsAlertEvent)
})
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.header-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.card-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.district-badge {
  font-size: 11px;
  color: #475569;
  background: #f1f5f9;
  padding: 1px 6px;
  border-radius: 4px;
}
.alert-list { display: flex; flex-direction: column; gap: 10px; max-height: 620px; overflow-y: auto; }
.alert-card {
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}
.alert-card:hover { border-color: #93c5fd; }
.alert-card.active { border-color: #2563eb; background: #eff6ff; }
.msg { margin: 6px 0; font-size: 13px; color: #334155; }
.sub { font-size: 12px; color: #64748b; }
.handler-mini { color: #059669; font-weight: 500; }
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
.pager-wrap { margin-top: 12px; display: flex; justify-content: flex-end; }
</style>
