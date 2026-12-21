<template>
  <div class="login-page">
    <el-card class="login-card" shadow="always">
      <h2 class="title">城市交通流量监测与短时预测系统</h2>
      <p class="sub">UTFP · Vue 3 + Spring Boot + Python + DeepSeek AI</p>
      <el-form :model="form" label-position="top" @submit.prevent="handleLogin">
        <el-form-item label="用户名">
          <el-input v-model="form.username" placeholder="请输入账号" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="form.password" type="password" show-password placeholder="请输入密码" />
        </el-form-item>
        <el-button type="primary" style="width: 100%; margin-top: 6px" :loading="loading" native-type="submit">
          登录系统
        </el-button>
      </el-form>
      <div class="hint">
        默认管理员：<code>admin / admin123</code><br />
        默认调度员：<code>dispatcher / 123456</code>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()
const loading = ref(false)
const form = reactive({ username: 'admin', password: '' })

async function handleLogin() {
  if (!form.username || !form.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    await auth.login(form.username, form.password)
    ElMessage.success('登录成功')
    router.push('/dashboard')
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #0f172a 0%, #1e3a8a 100%);
}
.login-card { width: 400px; border-radius: 14px; }
.title { margin: 0; font-size: 20px; text-align: center; }
.sub { margin: 6px 0 20px; font-size: 12px; color: #64748b; text-align: center; }
.hint {
  margin-top: 16px;
  padding: 10px;
  border-radius: 8px;
  background: #f8fafc;
  font-size: 12px;
  color: #475569;
  line-height: 1.7;
}
</style>
