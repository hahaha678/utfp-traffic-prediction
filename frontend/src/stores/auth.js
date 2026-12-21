import { defineStore } from 'pinia'
import { ref } from 'vue'
import http from '../api/http'

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem('utfp_token') || '')
  const user = ref(JSON.parse(localStorage.getItem('utfp_user') || 'null'))

  async function login(username, password) {
    const data = await http.post('/auth/login', { username, password })
    token.value = data.token
    user.value = data.user
    localStorage.setItem('utfp_token', data.token)
    localStorage.setItem('utfp_user', JSON.stringify(data.user))
  }

  function logout() {
    token.value = ''
    user.value = null
    localStorage.removeItem('utfp_token')
    localStorage.removeItem('utfp_user')
  }

  return { token, user, login, logout }
})
