<template>
  <el-card shadow="never">
    <template #header>
      <div class="between">
        <strong>历史预测任务记录</strong>
        <el-button size="small" :loading="loading" @click="emit('refresh')">刷新记录</el-button>
      </div>
    </template>
    <el-table :data="historyList" stripe v-loading="loading" max-height="320" empty-text="暂无预测任务记录">
      <el-table-column prop="id" label="ID" width="76" align="center" />
      <el-table-column label="监测卡口" min-width="180">
        <template #default="{ row }">
          {{ stationMap.get(Number(row.stationId)) || `卡口 #${row.stationId}` }}
        </template>
      </el-table-column>
      <el-table-column prop="modelName" label="预测模型" width="170">
        <template #default="{ row }">
          <el-tag size="small" :type="getModelTagType(row.modelName)" effect="light">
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
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<script setup>
import { formatDateTime, formatMetric, getModelTagType } from '../../utils/metrics'

defineProps({
  historyList: {
    type: Array,
    default: () => []
  },
  loading: {
    type: Boolean,
    default: false
  },
  stationMap: {
    type: Map,
    default: () => new Map()
  }
})

const emit = defineEmits(['refresh'])
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
</style>
