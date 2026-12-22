<template>
  <el-container class="layout">
    <el-header class="header">
      <div class="brand">
        <strong>城市交通流量监测与短时预测系统 (UTFP)</strong>
      </div>
      <el-menu mode="horizontal" :default-active="route.path" router :ellipsis="false" class="nav">
        <el-menu-item index="/dashboard">态势监控大屏</el-menu-item>
        <el-menu-item index="/predict">短时流量预测</el-menu-item>
        <el-menu-item index="/alerts">
          <span>拥堵预警 &amp; DeepSeek AI</span>
          <el-badge v-if="unreadAlerts > 0" :value="unreadAlerts" class="nav-badge" />
        </el-menu-item>
        <el-menu-item index="/stations">卡口与数据管理</el-menu-item>
        <el-menu-item v-if="isAdmin" index="/users">用户管理</el-menu-item>
        <el-menu-item v-if="isAdmin" index="/audit-logs">安全审计日志</el-menu-item>
      </el-menu>
      <div class="user-box">
        <el-tooltip :content="wsConnected ? 'WebSocket 实时推送通道已连接 (/topic/alerts)' : 'WebSocket 离线，自动重连中'">
          <span :class="['ws-pill', wsConnected ? 'online' : 'offline']">
            <i class="ws-dot"></i>{{ wsConnected ? '实时推送' : '重连中' }}
          </span>
        </el-tooltip>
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
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElNotification } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { AUTH_EXPIRED_EVENT } from '../api/http'
import { createAlertWsClient } from '../utils/wsClient'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const wsConnected = ref(false)
const unreadAlerts = ref(0)
let wsClient = null

const isAdmin = computed(() => auth.user?.role === 'ADMIN')
const roleLabel = computed(() => {
  if (auth.user?.role === 'ADMIN') return '系统管理员'
  if (auth.user?.role === 'DISPATCHER') return '交通调度员'
  return auth.user?.role || '普通用户'
})

watch(
  () => route.path,
  (p) => {
    if (p === '/alerts') unreadAlerts.value = 0
  }
)

async function onLogout() {
  wsClient?.disconnect()
  await auth.logout()
  router.push('/login')
}

function handleAuthExpired() {
  wsClient?.disconnect()
}

onMounted(() => {
  window.addEventListener(AUTH_EXPIRED_EVENT, handleAuthExpired)
  wsClient = createAlertWsClient({
    onStatusChange: (ok) => {
      wsConnected.value = ok
    },
    onEvent: (evt) => {
      window.dispatchEvent(new CustomEvent('utfp-alert-event', { detail: evt }))
      if (evt?.eventType === 'ALERT_CREATED') {
        if (route.path !== '/alerts') unreadAlerts.value += 1
        ElNotification({
          title: `新拥堵预警：${evt.stationName || '监测卡口'}`,
          message: evt.message || '检测到新的交通拥堵预警，请及时处置。',
          type: 'warning',
          duration: 5000
        })
      }
    }
  })
  wsClient.connect()
})

onUnmounted(() => {
  window.removeEventListener(AUTH_EXPIRED_EVENT, handleAuthExpired)
  wsClient?.disconnect()
})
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
.nav-badge { margin-left: 6px; line-height: 1; }
.user-box { display: flex; align-items: center; gap: 10px; font-size: 13px; white-space: nowrap; }
.ws-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid #e2e8f0;
}
.ws-pill.online { color: #16a34a; background: #f0fdf4; border-color: #bbf7d0; }
.ws-pill.offline { color: #d97706; background: #fffbeb; border-color: #fde68a; }
.ws-dot { width: 7px; height: 7px; border-radius: 50%; background: currentColor; }
.main { max-width: 1360px; width: 100%; margin: 0 auto; padding: 18px; }
</style>
