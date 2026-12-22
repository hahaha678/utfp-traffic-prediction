<template>
  <el-dialog v-model="dialogVisible" title="CSV 导入失败行明细" width="760px">
    <div v-if="summary" class="import-summary-bar">
      <span>新增：<b>{{ summary.imported }}</b> 条</span>
      <span>跳过：<b>{{ summary.skipped }}</b> 条</span>
      <span>触发预警：<b>{{ summary.alertsCreated }}</b> 条</span>
      <span class="danger-text">失败：<b>{{ summary.failedRows.length }}</b> 行</span>
    </div>
    <el-table :data="summary?.failedRows || []" stripe max-height="360">
      <el-table-column prop="line" label="行号" width="80" align="center" />
      <el-table-column prop="reason" label="失败原因" min-width="220" />
      <el-table-column prop="raw" label="原始行内容" min-width="280" show-overflow-tooltip>
        <template #default="{ row }">
          <code class="raw-code">{{ row.raw }}</code>
        </template>
      </el-table-column>
    </el-table>
    <template #footer>
      <el-button type="primary" @click="dialogVisible = false">我知道了</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  visible: {
    type: Boolean,
    default: false
  },
  summary: {
    type: Object,
    default: null
  }
})

const emit = defineEmits(['update:visible'])

const dialogVisible = computed({
  get: () => props.visible,
  set: (val) => emit('update:visible', val)
})
</script>

<style scoped>
.import-summary-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 10px 12px;
  background: #f8fafc;
  border-radius: 8px;
  margin-bottom: 12px;
  font-size: 13px;
}
.danger-text {
  color: #dc2626;
}
.raw-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  color: #334155;
}
</style>
