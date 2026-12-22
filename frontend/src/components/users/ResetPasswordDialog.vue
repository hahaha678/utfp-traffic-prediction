<template>
  <el-dialog
    v-model="dialogVisible"
    title="重置用户密码"
    width="440px"
    destroy-on-close
  >
    <el-alert
      v-if="user"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
      :title="`正在为用户「${user.realName || user.username}（${user.username}）」重置登录密码`"
    />
    <el-form ref="formRef" :model="form" :rules="rules" label-width="96px">
      <el-form-item label="新密码" prop="newPassword">
        <el-input
          v-model="form.newPassword"
          type="password"
          show-password
          placeholder="请输入至少 6 位新密码"
        />
      </el-form-item>
      <el-form-item label="确认密码" prop="confirmPassword">
        <el-input
          v-model="form.confirmPassword"
          type="password"
          show-password
          placeholder="请再次输入新密码"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialogVisible = false">取消</el-button>
      <el-button type="primary" :loading="resetting" @click="submitResetPassword">确认重置</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'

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

const emit = defineEmits(['update:visible', 'success'])

const formRef = ref(null)
const resetting = ref(false)
const form = reactive({
  newPassword: '',
  confirmPassword: ''
})

const dialogVisible = computed({
  get: () => props.visible,
  set: (val) => emit('update:visible', val)
})

const rules = {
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
        if (value !== form.newPassword) {
          callback(new Error('两次输入的密码不一致'))
        } else {
          callback()
        }
      },
      trigger: 'blur'
    }
  ]
}

watch(
  () => props.visible,
  (val) => {
    if (val) {
      form.newPassword = ''
      form.confirmPassword = ''
    }
  }
)

async function submitResetPassword() {
  if (!formRef.value || !props.user) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  resetting.value = true
  try {
    await http.put(`/users/${props.user.id}/reset-password`, {
      newPassword: form.newPassword
    })
    ElMessage.success(`已重置账号「${props.user.username}」的登录密码`)
    dialogVisible.value = false
    emit('success')
  } finally {
    resetting.value = false
  }
}
</script>
