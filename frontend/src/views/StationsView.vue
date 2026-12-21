<template>
  <el-card shadow="never">
    <template #header>
      <div class="between">
        <div class="title-wrap">
          <strong>路网监测卡口与历史流量 CSV 数据管理</strong>
          <el-tag v-if="!isAdmin" size="small" type="info" effect="light">
            只读视图 · 仅管理员可增删改卡口与导入 CSV
          </el-tag>
        </div>
        <div class="actions">
          <el-input
            v-model="keyword"
            placeholder="搜索卡口或行政区"
            clearable
            style="width: 200px"
            @input="onSearchInput"
          />
          <el-button :loading="exportingTraffic" @click="exportTrafficReport">
            导出流量报表
          </el-button>
          <el-button :loading="downloadingTemplate" @click="downloadTemplate">
            下载 CSV 模板
          </el-button>
          <el-upload
            v-if="isAdmin"
            action="/api/v1/records/import-csv"
            :headers="uploadHeaders"
            :show-file-list="false"
            accept=".csv"
            :on-success="onUploadSuccess"
            :on-error="onUploadError"
          >
            <el-button>导入 CSV 流量数据</el-button>
          </el-upload>
          <el-button v-if="isAdmin" type="primary" @click="openCreateDialog">+ 新增卡口</el-button>
        </div>
      </div>
    </template>

    <el-alert
      v-if="lastImportSummary"
      :type="lastImportSummary.failedRows.length ? 'warning' : 'success'"
      show-icon
      closable
      style="margin-bottom: 14px"
      @close="lastImportSummary = null"
    >
      <template #title>
        CSV 导入完成：新增 {{ lastImportSummary.imported }} 条，跳过 {{ lastImportSummary.skipped }} 条，触发预警 {{ lastImportSummary.alertsCreated }} 条
        <template v-if="lastImportSummary.failedRows.length">
          ，失败 {{ lastImportSummary.failedRows.length }} 行
          <el-button link type="warning" style="margin-left: 8px" @click="failedDialogVisible = true">
            查看失败行明细
          </el-button>
        </template>
      </template>
    </el-alert>

    <el-table :data="stations" stripe v-loading="loading">
      <el-table-column prop="stationCode" label="编号" width="110" />
      <el-table-column prop="stationName" label="卡口名称" min-width="180" />
      <el-table-column prop="district" label="行政区" width="100" />
      <el-table-column label="经纬度坐标" width="200">
        <template #default="{ row }">{{ row.longitude }}, {{ row.latitude }}</template>
      </el-table-column>
      <el-table-column prop="flowThreshold" label="拥堵阈值(辆/h)" width="135" align="right" />
      <el-table-column prop="speedThreshold" label="车速阈值(km/h)" width="135" align="right" />
      <el-table-column v-if="isAdmin" label="操作" width="130" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEditDialog(row)">编辑</el-button>
          <el-button link type="danger" @click="removeStation(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      v-if="total > 0"
      v-model:current-page="page"
      v-model:page-size="pageSize"
      :page-sizes="[5, 10, 20, 50]"
      :total="total"
      background
      layout="total, sizes, prev, pager, next"
      class="pager"
      @current-change="loadStations"
      @size-change="onPageSizeChange"
    />

    <el-dialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑监测卡口' : '新增监测卡口'"
      width="480px"
      destroy-on-close
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="110px">
        <el-form-item v-if="!isEdit" label="卡口编号" prop="stationCode">
          <el-input v-model="form.stationCode" placeholder="留空自动生成，如 JN-009" clearable />
        </el-form-item>
        <el-form-item v-else label="卡口编号">
          <el-input :model-value="form.stationCode" disabled />
        </el-form-item>
        <el-form-item label="卡口名称" prop="stationName">
          <el-input v-model="form.stationName" placeholder="请输入监测卡口名称" />
        </el-form-item>
        <el-form-item label="所属行政区" prop="district">
          <el-select v-model="form.district" style="width: 100%" placeholder="请选择行政区">
            <el-option v-for="d in districts" :key="d" :label="d" :value="d" />
          </el-select>
        </el-form-item>
        <el-form-item label="经度" prop="longitude">
          <el-input-number v-model="form.longitude" :precision="6" :step="0.01" style="width: 100%" />
        </el-form-item>
        <el-form-item label="纬度" prop="latitude">
          <el-input-number v-model="form.latitude" :precision="6" :step="0.01" style="width: 100%" />
        </el-form-item>
        <el-form-item label="拥堵阈值(辆/h)" prop="flowThreshold">
          <el-input-number v-model="form.flowThreshold" :min="1" :step="50" style="width: 100%" />
        </el-form-item>
        <el-form-item label="车速阈值(km/h)" prop="speedThreshold">
          <el-input-number v-model="form.speedThreshold" :min="1" :step="5" :precision="1" style="width: 100%" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitStation">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="failedDialogVisible" title="CSV 导入失败行明细" width="760px">
      <div v-if="lastImportSummary" class="import-summary-bar">
        <span>新增：<b>{{ lastImportSummary.imported }}</b> 条</span>
        <span>跳过：<b>{{ lastImportSummary.skipped }}</b> 条</span>
        <span>触发预警：<b>{{ lastImportSummary.alertsCreated }}</b> 条</span>
        <span class="danger-text">失败：<b>{{ lastImportSummary.failedRows.length }}</b> 行</span>
      </div>
      <el-table :data="lastImportSummary?.failedRows || []" stripe max-height="360">
        <el-table-column prop="line" label="行号" width="80" align="center" />
        <el-table-column prop="reason" label="失败原因" min-width="220" />
        <el-table-column prop="raw" label="原始行内容" min-width="280" show-overflow-tooltip>
          <template #default="{ row }">
            <code class="raw-code">{{ row.raw }}</code>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button type="primary" @click="failedDialogVisible = false">我知道了</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api/http'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const isAdmin = computed(() => auth.user?.role === 'ADMIN')
const districts = ['历下区', '市中区', '槐荫区', '天桥区', '历城区']

const stations = ref([])
const keyword = ref('')
const page = ref(1)
const pageSize = ref(10)
const total = ref(0)
const loading = ref(false)
const exportingTraffic = ref(false)
const downloadingTemplate = ref(false)
const dialogVisible = ref(false)
const isEdit = ref(false)
const editingId = ref(null)
const saving = ref(false)
const formRef = ref(null)

const lastImportSummary = ref(null)
const failedDialogVisible = ref(false)

const form = reactive({
  stationCode: '',
  stationName: '',
  district: '历下区',
  longitude: 117.0412,
  latitude: 36.642,
  flowThreshold: 1100,
  speedThreshold: 25
})

const rules = {
  stationName: [
    { required: true, message: '请输入卡口名称', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!value || !String(value).trim()) callback(new Error('卡口名称不能为空白'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  district: [{ required: true, message: '请选择所属行政区', trigger: 'change' }],
  longitude: [
    { required: true, message: '请输入经度', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value < -180 || value > 180) {
          callback(new Error('经度须在 -180 至 180 之间'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  latitude: [
    { required: true, message: '请输入纬度', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value < -90 || value > 90) {
          callback(new Error('纬度须在 -90 至 90 之间'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  flowThreshold: [
    { required: true, message: '请输入拥堵阈值', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value <= 0) {
          callback(new Error('拥堵阈值必须大于 0'))
        } else callback()
      },
      trigger: 'change'
    }
  ],
  speedThreshold: [
    { required: true, message: '请输入车速阈值', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (typeof value !== 'number' || Number.isNaN(value) || value <= 0) {
          callback(new Error('车速阈值必须大于 0'))
        } else callback()
      },
      trigger: 'change'
    }
  ]
}

const uploadHeaders = computed(() => ({
  Authorization: `Bearer ${localStorage.getItem('utfp_token') || ''}`
}))

function onSearchInput() {
  page.value = 1
  loadStations()
}

function onPageSizeChange() {
  page.value = 1
  loadStations()
}

async function loadStations() {
  loading.value = true
  try {
    const params = {
      page: page.value,
      size: pageSize.value
    }
    if (keyword.value) {
      params.keyword = keyword.value
    }
    const data = await http.get('/stations', { params })
    if (Array.isArray(data)) {
      stations.value = data
      total.value = data.length
    } else {
      stations.value = Array.isArray(data?.records) ? data.records : []
      total.value = Number(data?.total ?? stations.value.length)
      if (stations.value.length === 0 && page.value > 1) {
        page.value -= 1
        await loadStations()
      }
    }
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  isEdit.value = false
  editingId.value = null
  form.stationCode = ''
  form.stationName = ''
  form.district = '历下区'
  form.longitude = 117.0412
  form.latitude = 36.642
  form.flowThreshold = 1100
  form.speedThreshold = 25
  dialogVisible.value = true
}

function openEditDialog(row) {
  isEdit.value = true
  editingId.value = row.id
  form.stationCode = row.stationCode || ''
  form.stationName = row.stationName || ''
  form.district = row.district || '历下区'
  form.longitude = Number(row.longitude)
  form.latitude = Number(row.latitude)
  form.flowThreshold = Number(row.flowThreshold)
  form.speedThreshold = Number(row.speedThreshold || 25)
  dialogVisible.value = true
}

async function submitStation() {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  const payload = {
    stationName: form.stationName.trim(),
    district: form.district,
    longitude: form.longitude,
    latitude: form.latitude,
    flowThreshold: form.flowThreshold,
    speedThreshold: form.speedThreshold
  }
  if (!isEdit.value && form.stationCode.trim()) {
    payload.stationCode = form.stationCode.trim()
  }

  saving.value = true
  try {
    if (isEdit.value) {
      await http.put(`/stations/${editingId.value}`, payload)
      ElMessage.success('卡口信息已更新')
    } else {
      await http.post('/stations', payload)
      ElMessage.success('卡口新增成功')
    }
    dialogVisible.value = false
    await loadStations()
  } finally {
    saving.value = false
  }
}

async function removeStation(row) {
  try {
    await ElMessageBox.confirm(
      `确认删除卡口「${row.stationName} (${row.stationCode})」吗？`,
      '删除确认',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  await http.delete(`/stations/${row.id}`)
  ElMessage.success('已删除')
  await loadStations()
}

async function exportTrafficReport() {
  exportingTraffic.value = true
  try {
    const token = localStorage.getItem('utfp_token') || ''
    const kw = keyword.value.trim()
    let query = ''
    if (kw && districts.includes(kw)) {
      query = `?district=${encodeURIComponent(kw)}`
    } else if (kw && total.value === 1 && stations.value.length === 1) {
      query = `?stationId=${encodeURIComponent(stations.value[0].id)}`
    }
    const resp = await fetch(`/api/v1/reports/traffic-export${query}`, {
      headers: { Authorization: `Bearer ${token}` }
    })
    if (!resp.ok) {
      throw new Error(`流量报表导出失败 (${resp.status})`)
    }
    const blob = await resp.blob()
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'traffic_report.csv'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('流量统计报表导出成功')
  } catch (e) {
    ElMessage.error(e.message || '流量统计报表导出失败')
  } finally {
    exportingTraffic.value = false
  }
}

async function downloadTemplate() {
  downloadingTemplate.value = true
  try {
    const token = localStorage.getItem('utfp_token') || ''
    const resp = await fetch('/api/v1/records/import-template', {
      headers: { Authorization: `Bearer ${token}` }
    })
    if (!resp.ok) {
      throw new Error(`模板下载失败 (${resp.status})`)
    }
    const blob = await resp.blob()
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'traffic_import_template.csv'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('CSV 模板下载成功')
  } catch (e) {
    ElMessage.error(e.message || 'CSV 模板下载失败')
  } finally {
    downloadingTemplate.value = false
  }
}

function onUploadSuccess(res) {
  if (res && typeof res.code === 'number' && res.code !== 200) {
    ElMessage.error(res.message || 'CSV 导入失败')
    return
  }
  const d = res?.data || {}
  const failedRows = Array.isArray(d.failedRows) ? d.failedRows : []
  lastImportSummary.value = {
    imported: d.imported ?? 0,
    skipped: d.skipped ?? 0,
    alertsCreated: d.alertsCreated ?? 0,
    alertsSkippedDuplicate: d.alertsSkippedDuplicate ?? 0,
    failedRows
  }
  if (failedRows.length > 0) {
    ElMessage.warning(
      `CSV 导入完成：新增 ${lastImportSummary.value.imported} 条，跳过 ${lastImportSummary.value.skipped} 条，失败 ${failedRows.length} 行`
    )
    failedDialogVisible.value = true
  } else {
    ElMessage.success(
      `CSV 导入完成：新增 ${lastImportSummary.value.imported} 条，跳过 ${lastImportSummary.value.skipped} 条，触发预警 ${lastImportSummary.value.alertsCreated} 条`
    )
  }
  loadStations()
}

function onUploadError() {
  ElMessage.error('CSV 导入失败，请确认管理员权限与文件格式')
}

onMounted(loadStations)
</script>

<style scoped>
.between { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.title-wrap { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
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
.danger-text { color: #dc2626; }
.raw-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  color: #334155;
}
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
</style>
