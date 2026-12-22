import { defineStore } from 'pinia'
import { ref } from 'vue'
import http from '../api/http'

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem('utfp_token') || '')
  const user = ref(JSON.parse(localStorage.getItem('utfp_user') || 'null'))

  function clearAuth() {
    token.value = ''
    user.value = null
    localStorage.removeItem('utfp_token')
    localStorage.removeItem('utfp_user')
  }

  async function login(username, password) {
    const data = await http.post('/auth/login', { username, password })
    token.value = data.token
    user.value = data.user
    localStorage.setItem('utfp_token', data.token)
    localStorage.setItem('utfp_user', JSON.stringify(data.user))
  }

  async function logout() {
    if (token.value) {
      try {
        await http.post('/auth/logout')
      } catch {
        // 即使后端已过期也继续清理本地登录态
      }
    }
    clearAuth()
  }

  return { token, user, login, logout, clearAuth }
})
