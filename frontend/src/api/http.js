import axios from 'axios'
import { ElMessage } from 'element-plus'

const http = axios.create({
  baseURL: '/api/v1',
  timeout: 15000
})

http.interceptors.request.use((config) => {
  const token = localStorage.getItem('utfp_token')
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (res) => {
    const body = res.data
    if (body && typeof body.code === 'number' && (body.code < 200 || body.code >= 300)) {
      if (!res.config?.suppressErrorToast) {
        ElMessage.error(body.message || '请求失败')
      }
      const err = new Error(body.message || 'Error')
      err.code = body.code
      err.status = body.code
      err.response = res
      return Promise.reject(err)
    }
    return body?.data ?? body
  },
  (err) => {
    if (err.response?.status === 401) {
      localStorage.removeItem('utfp_token')
      localStorage.removeItem('utfp_user')
      window.location.href = '/login'
    } else if (!err.config?.suppressErrorToast) {
      ElMessage.error(err.response?.data?.message || err.message || '网络异常')
    }
    return Promise.reject(err)
  }
)

export default http
