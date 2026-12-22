<template>
  <el-card shadow="never" style="height: 100%">
    <template #header>
      <div class="between">
        <strong>三模型误差指标对比</strong>
        <span class="header-sub">越低越优</span>
      </div>
    </template>

    <div v-if="result">
      <el-table :data="metricsRows" border size="small" style="width: 100%">
        <el-table-column label="指标" min-width="92">
          <template #default="{ row }">
            <div class="metric-label-cell">
              <span>{{ row.label }}</span>
              <el-tooltip :content="row.tip" placement="top" effect="dark" :max-width="260">
                <el-icon class="tip-icon"><QuestionFilled /></el-icon>
              </el-tooltip>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="stGruColumnLabel" align="right" min-width="92">
          <template #default="{ row }">
            <span :class="{ 'best-val': row.bestKeys.includes('ST_GRU') }">
              {{ row.stGru }}{{ row.stGru !== '-' ? row.unit : '' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column :label="result?.fallback ? '启发式降级' : 'MLP_NN'" align="right" min-width="88">
          <template #default="{ row }">
            <span :class="{ 'best-val': row.bestKeys.includes('MLP_NN') }">
              {{ row.mlp }}{{ row.mlp !== '-' ? row.unit : '' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="EWMA" align="right" min-width="80">
          <template #default="{ row }">
            <span :class="{ 'best-val': row.bestKeys.includes('EWMA') }">
              {{ row.ewma }}{{ row.ewma !== '-' ? row.unit : '' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="最优" align="center" width="84">
          <template #default="{ row }">
            <el-tag
              v-if="row.winner !== 'TIE' && row.winner !== 'NONE'"
              size="small"
              :type="getWinnerTagType(row.winner)"
              effect="light"
            >
              {{ getWinnerTagLabel(row.winner, Boolean(result?.fallback)) }}
            </el-tag>
            <span v-else class="tie-text">{{ row.winner === 'TIE' ? '持平' : '-' }}</span>
          </template>
        </el-table-column>
      </el-table>

      <div class="peak-box">
        <div class="m-item">
          <span>预测峰值流量 ({{ primaryModelName }})</span>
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
          @click="emit('go-alerts', result.stationId)"
        >
          查看现有预警 (#{{ result.existingAlertId }}) →
        </el-button>
        <el-button
          v-if="!result.alertId"
          type="danger"
          :loading="dispatching"
          @click="emit('dispatch')"
        >
          主动派发预警工单
        </el-button>
        <el-button
          v-else
          type="primary"
          plain
          @click="emit('go-alerts', result.stationId)"
        >
          前往预警中心处置 (#{{ result.alertId }}) →
        </el-button>
      </div>
    </div>
    <el-empty v-else description="点击“开始三模型时空对比预测”查看评估指标" />
  </el-card>
</template>

<script setup>
import { QuestionFilled } from '@element-plus/icons-vue'
import { getWinnerTagLabel, getWinnerTagType } from '../../utils/metrics'

defineProps({
  result: {
    type: Object,
    default: null
  },
  primaryModelName: {
    type: String,
    default: '-'
  },
  stGruColumnLabel: {
    type: String,
    default: 'ST_GRU'
  },
  metricsRows: {
    type: Array,
    default: () => []
  },
  dispatching: {
    type: Boolean,
    default: false
  }
})

const emit = defineEmits(['dispatch', 'go-alerts'])
</script>

<style scoped>
.between { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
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
