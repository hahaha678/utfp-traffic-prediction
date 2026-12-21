<template>
  <el-container class="layout">
    <el-header class="header">
      <div class="brand">
        <strong>城市交通流量监测与短时预测系统 (UTFP)</strong>
      </div>
      <el-menu mode="horizontal" :default-active="route.path" router :ellipsis="false" class="nav">
        <el-menu-item index="/dashboard">态势监控大屏</el-menu-item>
        <el-menu-item index="/predict">短时流量预测</el-menu-item>
        <el-menu-item index="/alerts">拥堵预警 &amp; DeepSeek AI</el-menu-item>
        <el-menu-item index="/stations">卡口与数据管理</el-menu-item>
        <el-menu-item v-if="isAdmin" index="/audit-logs">安全审计日志</el-menu-item>
      </el-menu>
      <div class="user-box">
        <el-tag size="small" :type="isAdmin ? 'danger' : 'success'" effect="light">
          {{ roleLabel }}
        </el-tag>
        <span>{{ auth.user?.realName || auth.user?.username }}</span>
        <el-button link type="danger" @click="onLogout">退出</el-button>
      </div>
    </el-header>
    <el-main class="main">
      <router-view />
    </el-main>
  </el-container>
</template>

<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const isAdmin = computed(() => auth.user?.role === 'ADMIN')
const roleLabel = computed(() => {
  if (auth.user?.role === 'ADMIN') return '系统管理员'
  if (auth.user?.role === 'DISPATCHER') return '交通调度员'
  return auth.user?.role || '普通用户'
})

function onLogout() {
  auth.logout()
  router.push('/login')
}
</script>

<style scoped>
.layout { min-height: 100vh; }
.header {
  background: #ffffff;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.brand { font-size: 16px; color: #0f172a; white-space: nowrap; }
.nav { border-bottom: none; flex: 1; justify-content: center; }
.user-box { display: flex; align-items: center; gap: 10px; font-size: 13px; white-space: nowrap; }
.main { max-width: 1360px; width: 100%; margin: 0 auto; padding: 18px; }
</style>
