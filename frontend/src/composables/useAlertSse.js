import { onScopeDispose, ref } from 'vue'
import { EventStreamContentType, fetchEventSource } from '@microsoft/fetch-event-source'

function isAbortError(err) {
  return Boolean(err && (err.name === 'AbortError' || err.code === 20))
}

/**
 * 基于 @microsoft/fetch-event-source 的通用流式 POST SSE Composable。
 * 硬性防费约束：
 * 1. 显式启用 openWhenHidden: true，避免浏览器切换标签页时中断并自动重发 POST 请求；
 * 2. 在 onerror(err) 中完成状态清理与错误回调后务必 throw err，彻底阻断异常无限重试消耗 LLM Token。
 */
export function useAlertSse() {
  const streaming = ref(false)
  let activeController = null

  function abort() {
    if (activeController) {
      const ctrl = activeController
      activeController = null
      ctrl.abort()
    }
    streaming.value = false
  }

  async function start({
    url,
    body,
    headers = {},
    errorMessage = 'SSE 连接失败',
    getToken = () => localStorage.getItem('utfp_token') || '',
    onMeta,
    onChunk,
    onDone,
    onMessage,
    onAbort,
    onError
  }) {
    abort()

    const controller = new AbortController()
    activeController = controller
    streaming.value = true

    let abortedByCaller = false
    let errorNotified = false
    let doneReceived = false

    const handleAbortSignal = () => {
      abortedByCaller = true
    }
    controller.signal.addEventListener('abort', handleAbortSignal, { once: true })

    const token = getToken?.() || ''
    const requestHeaders = {
      Accept: EventStreamContentType,
      ...headers
    }
    if (token && !requestHeaders.Authorization) {
      requestHeaders.Authorization = `Bearer ${token}`
    }
    const hasBody = body !== undefined && body !== null
    if (hasBody && !requestHeaders['Content-Type']) {
      requestHeaders['Content-Type'] = 'application/json'
    }

    const cleanupState = () => {
      if (activeController === controller) {
        activeController = null
        streaming.value = false
      }
    }

    try {
      await fetchEventSource(url, {
        method: 'POST',
        headers: requestHeaders,
        body: hasBody ? (typeof body === 'string' ? body : JSON.stringify(body)) : undefined,
        signal: controller.signal,
        openWhenHidden: true,
        async onopen(response) {
          if (!response.ok) {
            let detail = ''
            try {
              const text = await response.text()
              if (text) {
                try {
                  const json = JSON.parse(text)
                  detail = json?.message || json?.msg || ''
                } catch {
                  detail = text.slice(0, 120)
                }
              }
            } catch {
              // 忽略响应体解析异常
            }
            throw new Error(detail || `${errorMessage} (${response.status})`)
          }
          const contentType = response.headers.get('content-type') || ''
          if (contentType && !contentType.toLowerCase().includes(EventStreamContentType)) {
            throw new Error(`${errorMessage}（响应类型异常: ${contentType}）`)
          }
        },
        onmessage(ev) {
          if (controller.signal.aborted) return
          const rawData = ev?.data
          if (!rawData || !String(rawData).trim()) return
          const eventName = (ev.event || 'message').trim()
          let payload
          try {
            payload = JSON.parse(rawData)
          } catch {
            return
          }
          if (eventName === 'meta') {
            onMeta?.(payload)
          } else if (eventName === 'chunk') {
            onChunk?.(payload?.content ?? '', payload)
          } else if (eventName === 'done') {
            doneReceived = true
            onDone?.(payload)
          }
          onMessage?.(eventName, payload)
        },
        onclose() {
          // 服务端正常结束 SSE 流，不再重连
        },
        onerror(err) {
          cleanupState()
          if (!controller.signal.aborted && !isAbortError(err) && !errorNotified) {
            errorNotified = true
            onError?.(err instanceof Error ? err : new Error(String(err || errorMessage)))
          }
          // 必须抛出错误以禁止 fetch-event-source 自动重试，避免重复触发计费 AI POST 请求
          throw err
        }
      })

      if (abortedByCaller || controller.signal.aborted) {
        onAbort?.()
        return { completed: false, aborted: true, doneReceived }
      }
      return { completed: true, aborted: false, doneReceived }
    } catch (err) {
      cleanupState()
      if (abortedByCaller || controller.signal.aborted || isAbortError(err)) {
        onAbort?.()
        return { completed: false, aborted: true, doneReceived }
      }
      if (!errorNotified) {
        errorNotified = true
        onError?.(err instanceof Error ? err : new Error(String(err || errorMessage)))
      }
      return { completed: false, aborted: false, error: err, doneReceived }
    } finally {
      controller.signal.removeEventListener('abort', handleAbortSignal)
      cleanupState()
    }
  }

  onScopeDispose(() => {
    abort()
  })

  return {
    streaming,
    start,
    abort
  }
}
