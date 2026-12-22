<template>
  <el-card shadow="never">
    <template #header>
      <div class="between">
        <div class="title-wrap">
          <strong>用户与角色管理</strong>
          <span class="sub-hint">管理系统登录账号、RBAC 角色权限、启停状态与安全密码重置</span>
        </div>
        <div class="actions">
          <el-input
            v-model="keyword"
            placeholder="搜索用户名或真实姓名"
            clearable
            style="width: 200px"
            @input="onFilterChange"
          />
          <el-select
            v-model="roleFilter"
            placeholder="角色筛选"
            style="width: 140px"
            @change="onFilterChange"
          >
            <el-option label="全部角色" value="" />
            <el-option label="系统管理员" value="ADMIN" />
            <el-option label="交通调度员" value="DISPATCHER" />
          </el-select>
          <el-select
            v-model="statusFilter"
            placeholder="状态筛选"
            style="width: 120px"
            @change="onFilterChange"
          >
            <el-option label="全部状态" value="" />
            <el-option label="启用" :value="1" />
            <el-option label="停用" :value="0" />
          </el-select>
          <el-button :loading="loading" @click="loadUsers">刷新</el-button>
          <el-button type="primary" @click="openCreateDialog">+ 新增用户</el-button>
        </div>
      </div>
    </template>

    <el-table :data="users" stripe v-loading="loading" empty-text="暂无匹配的用户记录">
      <el-table-column prop="id" label="ID" width="75" align="center" />
      <el-table-column prop="username" label="用户名" min-width="160">
        <template #default="{ row }">
          <div class="username-cell">
            <strong>{{ row.username }}</strong>
            <el-tag v-if="isCurrentUser(row)" size="small" type="primary" effect="plain">当前</el-tag>
            <el-tag v-if="isBuiltinAdmin(row)" size="small" type="info" effect="plain">内置</el-tag>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="realName" label="真实姓名" min-width="150" show-overflow-tooltip />
      <el-table-column prop="role" label="角色" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="row.role === 'ADMIN' ? 'danger' : 'success'" effect="light">
            {{ roleLabel(row.role) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="status" label="账号状态" width="150">
        <template #default="{ row }">
          <div class="status-cell">
            <el-tooltip
              :content="isCurrentUser(row) ? '不可停用当前登录账号' : (row.status === 1 ? '点击停用账号' : '点击启用账号')"
              placement="top"
            >
              <el-switch
                :model-value="row.status === 1"
                :disabled="isCurrentUser(row)"
                :loading="statusUpdatingId === row.id"
                @change="(val) => onToggleStatus(row, val)"
              />
            </el-tooltip>
            <el-tag size="small" :type="row.status === 1 ? 'success' : 'info'" effect="plain">
              {{ row.status === 1 ? '启用' : '停用' }}
            </el-tag>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="createdAt" label="创建时间" width="180">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="200" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEditDialog(row)">编辑</el-button>
          <el-button link type="warning" @click="openResetPwdDialog(row)">重置密码</el-button>
          <el-button
            link
            type="danger"
            :disabled="isCurrentUser(row) || isBuiltinAdmin(row)"
            @click="removeUser(row)"
          >
            删除
          </el-button>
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
      @current-change="loadUsers"
      @size-change="onPageSizeChange"
    />

    <UserFormDialog
      v-model:visible="dialogVisible"
      :user="editingUser"
      @saved="loadUsers"
    />

    <ResetPasswordDialog
      v-model:visible="resetPwdVisible"
      :user="resetTarget"
    />
  </el-card>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api/http'
import { useAuthStore } from '../stores/auth'
import { formatDateTime } from '../utils/metrics'
import UserFormDialog from '../components/users/UserFormDialog.vue'
import ResetPasswordDialog from '../components/users/ResetPasswordDialog.vue'

const auth = useAuthStore()

const users = ref([])
const keyword = ref('')
const roleFilter = ref('')
const statusFilter = ref('')
const page = ref(1)
const pageSize = ref(10)
const total = ref(0)
const loading = ref(false)
const statusUpdatingId = ref(null)

const dialogVisible = ref(false)
const editingUser = ref(null)

const resetPwdVisible = ref(false)
const resetTarget = ref(null)

function isCurrentUser(row) {
  return auth.user?.id != null && Number(auth.user.id) === Number(row.id)
}

function isBuiltinAdmin(row) {
  return String(row.username || '').trim().toLowerCase() === 'admin'
}

function roleLabel(role) {
  if (role === 'ADMIN') return '系统管理员'
  if (role === 'DISPATCHER') return '交通调度员'
  return role || '-'
}

function onFilterChange() {
  page.value = 1
  loadUsers()
}

function onPageSizeChange() {
  page.value = 1
  loadUsers()
}

async function loadUsers() {
  loading.value = true
  try {
    const params = {
      page: page.value,
      size: pageSize.value
    }
    if (keyword.value && keyword.value.trim()) {
      params.keyword = keyword.value.trim()
    }
    if (roleFilter.value) {
      params.role = roleFilter.value
    }
    if (statusFilter.value !== '' && statusFilter.value !== null && statusFilter.value !== undefined) {
      params.status = statusFilter.value
    }
    const data = await http.get('/users', { params })
    users.value = Array.isArray(data?.records) ? data.records : []
    total.value = Number(data?.total ?? users.value.length)
    if (users.value.length === 0 && page.value > 1) {
      page.value -= 1
      await loadUsers()
    }
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  editingUser.value = null
  dialogVisible.value = true
}

function openEditDialog(row) {
  editingUser.value = row
  dialogVisible.value = true
}

function openResetPwdDialog(row) {
  resetTarget.value = row
  resetPwdVisible.value = true
}

async function onToggleStatus(row, nextEnabled) {
  const nextStatus = nextEnabled ? 1 : 0
  statusUpdatingId.value = row.id
  try {
    const updated = await http.put(`/users/${row.id}`, { status: nextStatus })
    row.status = updated?.status ?? nextStatus
    ElMessage.success(nextStatus === 1 ? `已启用账号 ${row.username}` : `已停用账号 ${row.username}`)
  } catch {
    await loadUsers()
  } finally {
    statusUpdatingId.value = null
  }
}

async function removeUser(row) {
  try {
    await ElMessageBox.confirm(
      `确认删除用户「${row.realName || row.username}（${row.username}）」吗？删除后无法恢复。`,
      '删除用户确认',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  await http.delete(`/users/${row.id}`)
  ElMessage.success('用户已删除')
  await loadUsers()
}

onMounted(loadUsers)
</script>

<style scoped>
.between {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.title-wrap {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 10px;
}
.sub-hint {
  font-size: 12px;
  color: #64748b;
  font-weight: 400;
}
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.username-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}
.status-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
</style>
