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
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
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

    <!-- 新增/编辑用户弹窗 -->
    <el-dialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑用户信息' : '新增系统用户'"
      width="460px"
      destroy-on-close
    >
      <el-form ref="formRef" :model="form" :rules="formRules" label-width="96px">
        <el-form-item label="用户名" prop="username">
          <el-input
            v-model="form.username"
            :disabled="isEdit"
            placeholder="请输入登录用户名（唯一）"
            clearable
          />
        </el-form-item>
        <el-form-item v-if="!isEdit" label="初始密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            placeholder="请输入至少 6 位初始密码"
          />
        </el-form-item>
        <el-form-item label="真实姓名" prop="realName">
          <el-input v-model="form.realName" placeholder="请输入用户真实姓名" clearable />
        </el-form-item>
        <el-form-item label="系统角色" prop="role">
          <el-select
            v-model="form.role"
            style="width: 100%"
            :disabled="isEdit && editingIsSelf"
          >
            <el-option label="系统管理员 (ADMIN)" value="ADMIN" />
            <el-option label="交通调度员 (DISPATCHER)" value="DISPATCHER" />
          </el-select>
          <div v-if="isEdit && editingIsSelf" class="field-hint">
            当前登录管理员不可降级自身角色
          </div>
        </el-form-item>
        <el-form-item label="账号状态" prop="status">
          <el-radio-group v-model="form.status" :disabled="isEdit && editingIsSelf">
            <el-radio :value="1">启用</el-radio>
            <el-radio :value="0">停用</el-radio>
          </el-radio-group>
          <div v-if="isEdit && editingIsSelf" class="field-hint">
            当前登录管理员不可停用自身账号
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitUser">保存</el-button>
      </template>
    </el-dialog>

    <!-- 重置密码弹窗 -->
    <el-dialog
      v-model="resetPwdVisible"
      title="重置用户密码"
      width="440px"
      destroy-on-close
    >
      <el-alert
        v-if="resetTarget"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 16px"
        :title="`正在为用户「${resetTarget.realName || resetTarget.username}（${resetTarget.username}）」重置登录密码`"
      />
      <el-form ref="resetPwdFormRef" :model="resetPwdForm" :rules="resetPwdRules" label-width="96px">
        <el-form-item label="新密码" prop="newPassword">
          <el-input
            v-model="resetPwdForm.newPassword"
            type="password"
            show-password
            placeholder="请输入至少 6 位新密码"
          />
        </el-form-item>
        <el-form-item label="确认密码" prop="confirmPassword">
          <el-input
            v-model="resetPwdForm.confirmPassword"
            type="password"
            show-password
            placeholder="请再次输入新密码"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetPwdVisible = false">取消</el-button>
        <el-button type="primary" :loading="resettingPwd" @click="submitResetPassword">确认重置</el-button>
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
const isEdit = ref(false)
const editingId = ref(null)
const saving = ref(false)
const formRef = ref(null)

const form = reactive({
  username: '',
  password: '',
  realName: '',
  role: 'DISPATCHER',
  status: 1
})

const resetPwdVisible = ref(false)
const resetTarget = ref(null)
const resettingPwd = ref(false)
const resetPwdFormRef = ref(null)
const resetPwdForm = reactive({
  newPassword: '',
  confirmPassword: ''
})

const editingIsSelf = computed(() => {
  const myId = auth.user?.id
  return myId != null && editingId.value != null && Number(myId) === Number(editingId.value)
})

const formRules = computed(() => ({
  username: isEdit.value
    ? []
    : [
        { required: true, message: '请输入用户名', trigger: 'blur' },
        {
          validator: (_rule, value, callback) => {
            if (!value || !String(value).trim()) callback(new Error('用户名不能为空白'))
            else if (String(value).trim().length > 50) callback(new Error('用户名长度不能超过 50 个字符'))
            else callback()
          },
          trigger: 'blur'
        }
      ],
  password: isEdit.value
    ? []
    : [
        { required: true, message: '请输入初始密码', trigger: 'blur' },
        {
          validator: (_rule, value, callback) => {
            if (!value || !String(value).trim() || String(value).length < 6) {
              callback(new Error('密码长度不能少于 6 位'))
            } else {
              callback()
            }
          },
          trigger: 'blur'
        }
      ],
  realName: [
    { required: true, message: '请输入真实姓名', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!value || !String(value).trim()) callback(new Error('真实姓名不能为空白'))
        else if (String(value).trim().length > 50) callback(new Error('真实姓名长度不能超过 50 个字符'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  role: [{ required: true, message: '请选择角色', trigger: 'change' }],
  status: [{ required: true, message: '请选择账号状态', trigger: 'change' }]
}))

const resetPwdRules = {
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (!value || !String(value).trim() || String(value).length < 6) {
          callback(new Error('新密码长度不能少于 6 位'))
        } else {
          callback()
        }
      },
      trigger: 'blur'
    }
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (value !== resetPwdForm.newPassword) {
          callback(new Error('两次输入的密码不一致'))
        } else {
          callback()
        }
      },
      trigger: 'blur'
    }
  ]
}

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

function formatTime(val) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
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
  isEdit.value = false
  editingId.value = null
  form.username = ''
  form.password = ''
  form.realName = ''
  form.role = 'DISPATCHER'
  form.status = 1
  dialogVisible.value = true
}

function openEditDialog(row) {
  isEdit.value = true
  editingId.value = row.id
  form.username = row.username || ''
  form.password = ''
  form.realName = row.realName || ''
  form.role = row.role || 'DISPATCHER'
  form.status = row.status ?? 1
  dialogVisible.value = true
}

async function submitUser() {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  saving.value = true
  try {
    if (isEdit.value) {
      const updated = await http.put(`/users/${editingId.value}`, {
        realName: form.realName.trim(),
        role: form.role,
        status: form.status
      })
      if (editingIsSelf.value && auth.user && updated) {
        auth.user = {
          ...auth.user,
          realName: updated.realName,
          role: updated.role
        }
        localStorage.setItem('utfp_user', JSON.stringify(auth.user))
      }
      ElMessage.success('用户信息已更新')
    } else {
      await http.post('/users', {
        username: form.username.trim(),
        password: form.password,
        realName: form.realName.trim(),
        role: form.role,
        status: form.status
      })
      ElMessage.success('用户创建成功')
    }
    dialogVisible.value = false
    await loadUsers()
  } finally {
    saving.value = false
  }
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

function openResetPwdDialog(row) {
  resetTarget.value = row
  resetPwdForm.newPassword = ''
  resetPwdForm.confirmPassword = ''
  resetPwdVisible.value = true
}

async function submitResetPassword() {
  if (!resetPwdFormRef.value || !resetTarget.value) return
  const valid = await resetPwdFormRef.value.validate().catch(() => false)
  if (!valid) return

  resettingPwd.value = true
  try {
    await http.put(`/users/${resetTarget.value.id}/reset-password`, {
      newPassword: resetPwdForm.newPassword
    })
    ElMessage.success(`已重置账号「${resetTarget.value.username}」的登录密码`)
    resetPwdVisible.value = false
  } finally {
    resettingPwd.value = false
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
.field-hint {
  width: 100%;
  font-size: 12px;
  color: #64748b;
  line-height: 1.4;
  margin-top: 4px;
}
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
</style>
