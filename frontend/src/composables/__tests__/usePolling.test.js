import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import { usePolling } from '../usePolling'

function setDocumentHidden(hidden) {
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    get: () => hidden
  })
}

describe('usePolling', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    setDocumentHidden(false)
  })

  afterEach(() => {
    vi.useRealTimers()
    setDocumentHidden(false)
  })

  it('triggers callback on interval and supports immediate execution', async () => {
    const task = vi.fn()
    const polling = usePolling(task, 1000, { immediate: true })

    polling.start()
    expect(polling.isActive.value).toBe(true)
    expect(task).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(2)

    await vi.advanceTimersByTimeAsync(2000)
    expect(task).toHaveBeenCalledTimes(4)

    polling.stop()
    expect(polling.isActive.value).toBe(false)
    await vi.advanceTimersByTimeAsync(3000)
    expect(task).toHaveBeenCalledTimes(4)
  })

  it('prevents overlapping in-flight executions', async () => {
    let resolvePending
    const task = vi.fn(
      () =>
        new Promise((resolve) => {
          resolvePending = resolve
        })
    )

    const polling = usePolling(task, 1000)
    polling.start()

    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(1)
    expect(polling.isRunning.value).toBe(true)

    // 多个周期内前一次请求尚未完成，不应重叠触发
    await vi.advanceTimersByTimeAsync(3000)
    await polling.trigger()
    expect(task).toHaveBeenCalledTimes(1)

    resolvePending()
    await Promise.resolve()
    expect(polling.isRunning.value).toBe(false)

    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(2)

    resolvePending()
    polling.stop()
  })

  it('pauses when document becomes hidden and resumes when visible again', async () => {
    const task = vi.fn()
    const polling = usePolling(task, 1000, {
      pauseWhenHidden: true,
      immediateOnResume: false
    })

    polling.start()
    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(1)

    setDocumentHidden(true)
    document.dispatchEvent(new Event('visibilitychange'))
    expect(polling.isPaused.value).toBe(true)

    await vi.advanceTimersByTimeAsync(5000)
    expect(task).toHaveBeenCalledTimes(1)

    setDocumentHidden(false)
    document.dispatchEvent(new Event('visibilitychange'))
    expect(polling.isPaused.value).toBe(false)
    expect(task).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(2)

    polling.stop()
  })

  it('refreshes immediately upon becoming visible when immediateOnResume is true', async () => {
    const task = vi.fn()
    const polling = usePolling(task, 2000, {
      pauseWhenHidden: true,
      immediateOnResume: true
    })

    polling.start()
    setDocumentHidden(true)
    document.dispatchEvent(new Event('visibilitychange'))

    setDocumentHidden(false)
    document.dispatchEvent(new Event('visibilitychange'))
    expect(task).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(2000)
    expect(task).toHaveBeenCalledTimes(2)
    polling.stop()
  })

  it('cleans up timer and visibility listener on scope dispose', async () => {
    const addSpy = vi.spyOn(document, 'addEventListener')
    const removeSpy = vi.spyOn(document, 'removeEventListener')
    const task = vi.fn()

    const scope = effectScope()
    let polling
    scope.run(() => {
      polling = usePolling(task, 1000)
      polling.start()
    })

    expect(addSpy).toHaveBeenCalledWith('visibilitychange', expect.any(Function))
    await vi.advanceTimersByTimeAsync(1000)
    expect(task).toHaveBeenCalledTimes(1)

    scope.stop()

    expect(polling.isActive.value).toBe(false)
    expect(removeSpy).toHaveBeenCalledWith('visibilitychange', expect.any(Function))

    await vi.advanceTimersByTimeAsync(3000)
    expect(task).toHaveBeenCalledTimes(1)

    addSpy.mockRestore()
    removeSpy.mockRestore()
  })

  it('supports restart with updated interval and forwards errors to onError without halting', async () => {
    const onError = vi.fn()
    let count = 0
    const task = vi.fn(async () => {
      count += 1
      if (count === 1) throw new Error('temporary network blip')
    })

    const polling = usePolling(task, 1000, { onError })
    polling.start()

    await vi.advanceTimersByTimeAsync(1000)
    expect(onError).toHaveBeenCalledTimes(1)

    polling.restart(500)
    await vi.advanceTimersByTimeAsync(500)
    expect(task).toHaveBeenCalledTimes(2)

    polling.stop()
  })
})
