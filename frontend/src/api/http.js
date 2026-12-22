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

function extractTraceId(response) {
  const headerTraceId =
    response?.headers?.['x-trace-id'] ||
    response?.headers?.['X-Trace-Id'] ||
    (typeof response?.headers?.get === 'function' ? response.headers.get('x-trace-id') : null)
  const raw = headerTraceId || response?.data?.traceId
  if (raw == null) return ''
  return String(raw).trim()
}

function appendTraceIdIfNeeded(message, status, response) {
  const isServerOrNetworkError = status == null || status >= 500
  if (!isServerOrNetworkError) return message
  const traceId = extractTraceId(response)
  return traceId ? `${message} (TraceId: ${traceId})` : message
}

http.interceptors.response.use(
  (res) => {
    const body = res.data
    if (body && typeof body.code === 'number' && (body.code < 200 || body.code >= 300)) {
      if (!res.config?.suppressErrorToast) {
        const baseMsg = body.message || '请求失败'
        ElMessage.error(appendTraceIdIfNeeded(baseMsg, body.code, res))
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
      const baseMsg = err.response?.data?.message || err.message || '网络异常'
      const status = err.response?.status
      ElMessage.error(appendTraceIdIfNeeded(baseMsg, status, err.response))
    }
    return Promise.reject(err)
  }
)

export default http
