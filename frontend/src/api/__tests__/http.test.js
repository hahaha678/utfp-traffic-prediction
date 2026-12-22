import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const messageErrorSpy = vi.hoisted(() => vi.fn())

vi.mock('element-plus', () => ({
  ElMessage: {
    error: messageErrorSpy
  }
}))

import http, { AUTH_EXPIRED_EVENT, registerUnauthorizedHandler } from '../http'
import { useAuthStore } from '../../stores/auth'

describe('http client interceptors', () => {
  let originalAdapter

  beforeEach(() => {
    originalAdapter = http.defaults.adapter
    localStorage.clear()
    messageErrorSpy.mockReset()
    registerUnauthorizedHandler(null)
    setActivePinia(createPinia())
  })

  afterEach(() => {
    http.defaults.adapter = originalAdapter
    registerUnauthorizedHandler(null)
  })

  it('injects Authorization Bearer token when utfp_token exists and unwraps data', async () => {
    localStorage.setItem('utfp_token', 'my-jwt-token')
    const adapter = vi.fn(async (config) => ({
      data: { code: 200, message: 'OK', data: { total: 42 } },
      status: 200,
      statusText: 'OK',
      headers: {},
      config
    }))
    http.defaults.adapter = adapter

    const result = await http.get('/dashboard/summary')

    expect(result).toEqual({ total: 42 })
    expect(adapter).toHaveBeenCalledTimes(1)
    const sentConfig = adapter.mock.calls[0][0]
    expect(sentConfig.headers.Authorization).toBe('Bearer my-jwt-token')
  })

  it('appends TraceId to toast message on 5xx errors and respects suppressErrorToast', async () => {
    http.defaults.adapter = vi.fn(async (config) => {
      const error = new Error('Internal Server Error')
      error.config = config
      error.response = {
        status: 500,
        headers: { 'x-trace-id': 'trace-500-abc' },
        data: { message: '服务内部异常' }
      }
      throw error
    })

    await expect(http.get('/stations')).rejects.toThrow('Internal Server Error')
    expect(messageErrorSpy).toHaveBeenCalledWith('服务内部异常 (TraceId: trace-500-abc)')

    messageErrorSpy.mockReset()
    await expect(http.get('/stations', { suppressErrorToast: true })).rejects.toThrow()
    expect(messageErrorSpy).not.toHaveBeenCalled()
  })

  it('does not append TraceId on 4xx business errors', async () => {
    http.defaults.adapter = vi.fn(async (config) => ({
      data: { code: 400, message: '参数校验失败', traceId: 'trace-400-xyz' },
      status: 200,
      statusText: 'OK',
      headers: { 'x-trace-id': 'trace-400-xyz' },
      config
    }))

    await expect(http.post('/stations', {})).rejects.toThrow('参数校验失败')
    expect(messageErrorSpy).toHaveBeenCalledWith('参数校验失败')
  })

  it('handles 401 by clearing Pinia auth, dispatching WS expire event, and using router.replace without window.location.href reload', async () => {
    localStorage.setItem('utfp_token', 'expired-token')
    localStorage.setItem('utfp_user', JSON.stringify({ username: 'admin', role: 'ADMIN' }))
    const authStore = useAuthStore()
    expect(authStore.token).toBe('expired-token')
    expect(authStore.user).toEqual({ username: 'admin', role: 'ADMIN' })

    const routerReplace = vi.fn(async () => {})
    const currentPath = { value: '/dashboard' }
    registerUnauthorizedHandler(async () => {
      authStore.clearAuth()
      if (currentPath.value !== '/login') {
        await routerReplace('/login')
      }
    })

    const wsDisconnectSpy = vi.fn()
    window.addEventListener(AUTH_EXPIRED_EVENT, wsDisconnectSpy)

    const hrefBefore = window.location.href

    http.defaults.adapter = vi.fn(async (config) => {
      const error = new Error('Unauthorized')
      error.config = config
      error.response = { status: 401, headers: {}, data: { message: 'Token expired' } }
      throw error
    })

    await expect(http.get('/dashboard/summary')).rejects.toThrow('Unauthorized')

    window.removeEventListener(AUTH_EXPIRED_EVENT, wsDisconnectSpy)

    expect(authStore.token).toBe('')
    expect(authStore.user).toBeNull()
    expect(localStorage.getItem('utfp_token')).toBeNull()
    expect(localStorage.getItem('utfp_user')).toBeNull()
    expect(wsDisconnectSpy).toHaveBeenCalledTimes(1)
    expect(routerReplace).toHaveBeenCalledTimes(1)
    expect(routerReplace).toHaveBeenCalledWith('/login')
    expect(window.location.href).toBe(hrefBefore)
    expect(messageErrorSpy).not.toHaveBeenCalled()
  })

  it('deduplicates concurrent 401 responses via re-entrancy lock and recovers after redirect settles', async () => {
    let resolveRedirect
    const redirectSpy = vi.fn(
      () =>
        new Promise((resolve) => {
          resolveRedirect = resolve
        })
    )
    registerUnauthorizedHandler(redirectSpy)

    const wsExpiredSpy = vi.fn()
    window.addEventListener(AUTH_EXPIRED_EVENT, wsExpiredSpy)

    http.defaults.adapter = vi.fn(async (config) => {
      const error = new Error('Unauthorized')
      error.config = config
      error.response = { status: 401, headers: {}, data: {} }
      throw error
    })

    const results = await Promise.allSettled([
      http.get('/dashboard/summary'),
      http.get('/dashboard/map-stations'),
      http.get('/simulator/status')
    ])

    expect(results.every((r) => r.status === 'rejected')).toBe(true)
    expect(redirectSpy).toHaveBeenCalledTimes(1)
    expect(wsExpiredSpy).toHaveBeenCalledTimes(1)

    // 模拟跳转完成后，后续新会话再遇到 401 仍可正常触发
    resolveRedirect()
    await Promise.resolve()

    await expect(http.get('/dashboard/summary')).rejects.toThrow('Unauthorized')
    expect(redirectSpy).toHaveBeenCalledTimes(2)

    window.removeEventListener(AUTH_EXPIRED_EVENT, wsExpiredSpy)
  })
})
