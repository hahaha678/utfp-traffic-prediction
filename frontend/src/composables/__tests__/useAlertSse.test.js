import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'

const fetchEventSourceMock = vi.hoisted(() => vi.fn())

vi.mock('@microsoft/fetch-event-source', () => ({
  EventStreamContentType: 'text/event-stream',
  fetchEventSource: fetchEventSourceMock
}))

import { useAlertSse } from '../useAlertSse'

describe('useAlertSse', () => {
  let scopes = []

  function createScopedSse() {
    const scope = effectScope()
    scopes.push(scope)
    let sse
    scope.run(() => {
      sse = useAlertSse()
    })
    return { scope, sse }
  }

  beforeEach(() => {
    fetchEventSourceMock.mockReset()
    localStorage.clear()
    scopes = []
  })

  afterEach(() => {
    for (const scope of scopes) {
      scope.stop()
    }
    scopes = []
  })

  it('enforces POST, Authorization header, and openWhenHidden: true, and dispatches meta/chunk/done events', async () => {
    localStorage.setItem('utfp_token', 'sse-token-888')
    const onMeta = vi.fn()
    const onChunk = vi.fn()
    const onDone = vi.fn()
    const onMessage = vi.fn()

    fetchEventSourceMock.mockImplementationOnce(async (_url, opts) => {
      await opts.onopen({
        ok: true,
        status: 200,
        headers: new Headers({ 'content-type': 'text/event-stream; charset=utf-8' })
      })
      opts.onmessage({ event: 'meta', data: JSON.stringify({ model: 'deepseek-chat' }) })
      opts.onmessage({ event: 'chunk', data: JSON.stringify({ content: '建议疏导经十路' }) })
      opts.onmessage({ event: 'chunk', data: 'not-json' })
      opts.onmessage({ event: 'done', data: JSON.stringify({ totalTokens: 120 }) })
      opts.onclose()
    })

    const { sse } = createScopedSse()
    const result = await sse.start({
      url: '/api/v1/alerts/1/ai-advice/stream',
      body: { prompt: '请给出疏导建议' },
      onMeta,
      onChunk,
      onDone,
      onMessage
    })

    expect(fetchEventSourceMock).toHaveBeenCalledTimes(1)
    const [url, options] = fetchEventSourceMock.mock.calls[0]
    expect(url).toBe('/api/v1/alerts/1/ai-advice/stream')
    expect(options.method).toBe('POST')
    expect(options.openWhenHidden).toBe(true)
    expect(options.headers.Authorization).toBe('Bearer sse-token-888')
    expect(options.headers.Accept).toBe('text/event-stream')
    expect(options.headers['Content-Type']).toBe('application/json')
    expect(options.body).toBe(JSON.stringify({ prompt: '请给出疏导建议' }))

    expect(onMeta).toHaveBeenCalledWith({ model: 'deepseek-chat' })
    expect(onChunk).toHaveBeenCalledWith('建议疏导经十路', { content: '建议疏导经十路' })
    expect(onDone).toHaveBeenCalledWith({ totalTokens: 120 })
    expect(onMessage).toHaveBeenCalledTimes(3)
    expect(sse.streaming.value).toBe(false)
    expect(result).toEqual({ completed: true, aborted: false, doneReceived: true })
  })

  it('rethrows error in onerror to block automatic retries and notifies onError once', async () => {
    const onError = vi.fn()
    const streamErr = new Error('LLM upstream timeout')
    let onerrorThrew = false

    fetchEventSourceMock.mockImplementationOnce(async (_url, opts) => {
      try {
        opts.onerror(streamErr)
      } catch (caught) {
        onerrorThrew = caught === streamErr
        throw caught
      }
    })

    const { sse } = createScopedSse()
    const res = await sse.start({
      url: '/api/v1/alerts/2/ai-advice/stream',
      onError
    })

    expect(onerrorThrew).toBe(true)
    expect(onError).toHaveBeenCalledTimes(1)
    expect(onError).toHaveBeenCalledWith(streamErr)
    expect(sse.streaming.value).toBe(false)
    expect(res.completed).toBe(false)
    expect(res.aborted).toBe(false)
    expect(res.error).toBe(streamErr)
  })

  it('handles caller abort cleanly without triggering onError', async () => {
    const onAbort = vi.fn()
    const onError = vi.fn()
    let capturedSignal

    fetchEventSourceMock.mockImplementationOnce(
      (_url, opts) =>
        new Promise((_resolve, reject) => {
          capturedSignal = opts.signal
          opts.signal.addEventListener('abort', () => {
            const abortErr = new Error('The operation was aborted')
            abortErr.name = 'AbortError'
            reject(abortErr)
          })
        })
    )

    const { sse } = createScopedSse()
    const pending = sse.start({
      url: '/api/v1/alerts/3/ai-advice/stream',
      onAbort,
      onError
    })

    expect(sse.streaming.value).toBe(true)
    sse.abort()
    expect(capturedSignal.aborted).toBe(true)

    const res = await pending
    expect(sse.streaming.value).toBe(false)
    expect(onAbort).toHaveBeenCalledTimes(1)
    expect(onError).not.toHaveBeenCalled()
    expect(res).toEqual({ completed: false, aborted: true, doneReceived: false })
  })

  it('rejects non-ok response in onopen with parsed server message', async () => {
    const onError = vi.fn()

    fetchEventSourceMock.mockImplementationOnce(async (_url, opts) => {
      await opts.onopen({
        ok: false,
        status: 429,
        headers: new Headers({ 'content-type': 'application/json' }),
        text: async () => JSON.stringify({ message: 'DeepSeek 限流中，请稍后重试' })
      })
    })

    const { sse } = createScopedSse()
    const res = await sse.start({
      url: '/api/v1/alerts/4/ai-advice/stream',
      onError
    })

    expect(res.completed).toBe(false)
    expect(onError).toHaveBeenCalledTimes(1)
    expect(onError.mock.calls[0][0].message).toBe('DeepSeek 限流中，请稍后重试')
  })

  it('aborts active stream when owning Vue effectScope is disposed', async () => {
    let capturedSignal
    fetchEventSourceMock.mockImplementationOnce(
      (_url, opts) =>
        new Promise((_resolve, reject) => {
          capturedSignal = opts.signal
          opts.signal.addEventListener('abort', () => {
            const err = new Error('Aborted')
            err.name = 'AbortError'
            reject(err)
          })
        })
    )

    const { scope, sse } = createScopedSse()
    const pending = sse.start({ url: '/api/v1/alerts/5/ai-advice/stream' })

    scope.stop()
    expect(capturedSignal.aborted).toBe(true)
    const res = await pending
    expect(res.aborted).toBe(true)
  })
})
