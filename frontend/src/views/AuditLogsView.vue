<template>
  <el-card shadow="never">
    <template #header>
      <div class="between">
        <div>
          <strong>安全审计日志</strong>
          <span class="sub-hint">记录登录认证、卡口变更、数据导入与预警处置等关键操作</span>
        </div>
        <div class="actions">
          <span class="label">显示条数</span>
          <el-select v-model="limit" style="width: 110px" @change="loadLogs">
            <el-option :value="20" label="20 条" />
            <el-option :value="50" label="50 条" />
            <el-option :value="100" label="100 条" />
            <el-option :value="200" label="200 条" />
          </el-select>
          <el-button :loading="loading" @click="loadLogs">刷新</el-button>
        </div>
      </div>
    </template>

    <el-table v-loading="loading" :data="logs" stripe empty-text="暂无审计日志记录">
      <el-table-column prop="createdAt" label="时间" width="180">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作人" width="180">
        <template #default="{ row }">
          <div class="operator">
            <strong>{{ row.realName || row.username || '系统' }}</strong>
            <span v-if="row.username" class="username">({{ row.username }})</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="action" label="动作类型" width="170">
        <template #default="{ row }">
          <el-tag size="small" :type="actionTagType(row.action)" effect="light">
            {{ row.action }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="target" label="操作对象" min-width="240" show-overflow-tooltip>
        <template #default="{ row }">{{ row.target || '-' }}</template>
      </el-table-column>
      <el-table-column prop="clientIp" label="客户端 IP" width="150">
        <template #default="{ row }">
          <code class="ip-code">{{ row.clientIp || '-' }}</code>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import http from '../api/http'

const logs = ref([])
const limit = ref(50)
const loading = ref(false)

function formatTime(val) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
}

function actionTagType(action) {
  if (!action) return 'info'
  const a = String(action).toUpperCase()
  if (a.includes('DELETE')) return 'danger'
  if (a.includes('CREATE') || a.includes('IMPORT')) return 'success'
  if (a.includes('UPDATE') || a.includes('HANDLE')) return 'warning'
  if (a.includes('LOGIN')) return 'primary'
  return 'info'
}

async function loadLogs() {
  loading.value = true
  try {
    const data = await http.get(`/audit-logs?limit=${limit.value}`)
    logs.value = Array.isArray(data) ? data : []
  } finally {
    loading.value = false
  }
}

onMounted(loadLogs)
</script>

<style scoped>
.between {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.sub-hint {
  margin-left: 10px;
  font-size: 12px;
  color: #64748b;
  font-weight: 400;
}
.actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.label {
  font-size: 13px;
  color: #475569;
}
.operator {
  display: flex;
  align-items: center;
  gap: 4px;
}
.username {
  font-size: 12px;
  color: #64748b;
}
.ip-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  color: #334155;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
}
</style>
