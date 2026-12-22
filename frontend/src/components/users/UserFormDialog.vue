<template>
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
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'
import { useAuthStore } from '../../stores/auth'

const props = defineProps({
  visible: {
    type: Boolean,
    default: false
  },
  user: {
    type: Object,
    default: null
  }
})

const emit = defineEmits(['update:visible', 'saved'])

const auth = useAuthStore()
const formRef = ref(null)
const saving = ref(false)

const form = reactive({
  username: '',
  password: '',
  realName: '',
  role: 'DISPATCHER',
  status: 1
})

const dialogVisible = computed({
  get: () => props.visible,
  set: (val) => emit('update:visible', val)
})

const isEdit = computed(() => props.user?.id != null)

const editingIsSelf = computed(() => {
  const myId = auth.user?.id
  return myId != null && props.user?.id != null && Number(myId) === Number(props.user.id)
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

function syncFormFromProps() {
  if (props.user?.id != null) {
    form.username = props.user.username || ''
    form.password = ''
    form.realName = props.user.realName || ''
    form.role = props.user.role || 'DISPATCHER'
    form.status = props.user.status ?? 1
  } else {
    form.username = ''
    form.password = ''
    form.realName = ''
    form.role = 'DISPATCHER'
    form.status = 1
  }
}

watch(
  () => props.visible,
  (val) => {
    if (val) syncFormFromProps()
  },
  { immediate: true }
)

async function submitUser() {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  saving.value = true
  try {
    if (isEdit.value) {
      const updated = await http.put(`/users/${props.user.id}`, {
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
    emit('saved')
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.field-hint {
  width: 100%;
  font-size: 12px;
  color: #64748b;
  line-height: 1.4;
  margin-top: 4px;
}
</style>
