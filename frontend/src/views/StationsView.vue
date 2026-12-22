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

    <StationFormDialog
      v-model:visible="dialogVisible"
      :station="editingStation"
      :districts="districts"
      @saved="loadStations"
    />

    <StationCsvImportDialog
      v-model:visible="failedDialogVisible"
      :summary="lastImportSummary"
    />
  </el-card>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api/http'
import { useAuthStore } from '../stores/auth'
import StationFormDialog from '../components/stations/StationFormDialog.vue'
import StationCsvImportDialog from '../components/stations/StationCsvImportDialog.vue'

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
const editingStation = ref(null)

const lastImportSummary = ref(null)
const failedDialogVisible = ref(false)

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
  editingStation.value = null
  dialogVisible.value = true
}

function openEditDialog(row) {
  editingStation.value = row
  dialogVisible.value = true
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

async function downloadCsv(url, filename, errorLabel) {
  const token = localStorage.getItem('utfp_token') || ''
  const resp = await fetch(url, {
    headers: { Authorization: `Bearer ${token}` }
  })
  if (!resp.ok) {
    throw new Error(`${errorLabel} (${resp.status})`)
  }
  const blob = await resp.blob()
  const objectUrl = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = objectUrl
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(objectUrl)
}

async function exportTrafficReport() {
  exportingTraffic.value = true
  try {
    const kw = keyword.value.trim()
    let query = ''
    if (kw && districts.includes(kw)) {
      query = `?district=${encodeURIComponent(kw)}`
    } else if (kw && total.value === 1 && stations.value.length === 1) {
      query = `?stationId=${encodeURIComponent(stations.value[0].id)}`
    }
    await downloadCsv(`/api/v1/reports/traffic-export${query}`, 'traffic_report.csv', '流量报表导出失败')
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
    await downloadCsv('/api/v1/records/import-template', 'traffic_import_template.csv', '模板下载失败')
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
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
</style>
