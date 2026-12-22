import { getCurrentScope, onScopeDispose, readonly, ref, unref } from 'vue'

/**
 * 通用轮询 Composable，支持页面隐藏自动暂停/恢复与 in-flight 防重入保护。
 *
 * @param {() => void | Promise<void>} callback 每次轮询执行的异步或同步任务
 * @param {number | import('vue').Ref<number> | (() => number)} intervalMs 轮询间隔（毫秒）
 * @param {object} [options] 可选配置
 * @param {boolean} [options.immediate=false] 调用 `start()` 时是否立即执行一次
 * @param {boolean} [options.pauseWhenHidden=true] 页面 `document.hidden` 时是否自动暂停并在恢复可见时重启
 * @param {boolean} [options.immediateOnResume=false] 页面从隐藏恢复可见时是否立即触发一次刷新
 * @param {(err: unknown) => void} [options.onError] 任务抛错时的可选回调（避免吞错或阻断后续轮询）
 * @returns {{
 *   start: () => void,
 *   stop: () => void,
 *   restart: (nextIntervalMs?: number) => void,
 *   trigger: () => Promise<void>,
 *   isActive: import('vue').DeepReadonly<import('vue').Ref<boolean>>,
 *   isRunning: import('vue').DeepReadonly<import('vue').Ref<boolean>>,
 *   isPaused: import('vue').DeepReadonly<import('vue').Ref<boolean>>
 * }}
 */
export function usePolling(callback, intervalMs, options = {}) {
  const { immediate = false, pauseWhenHidden = true, immediateOnResume = false, onError } = options

  const isActive = ref(false)
  const isRunning = ref(false)
  const isPaused = ref(false)

  let timerId = null
  let visibilityBound = false
  let overrideIntervalMs = null

  function resolveInterval() {
    const raw =
      overrideIntervalMs !== null
        ? overrideIntervalMs
        : typeof intervalMs === 'function'
          ? intervalMs()
          : unref(intervalMs)
    const parsed = Number(raw)
    return Number.isFinite(parsed) && parsed > 0 ? parsed : 1000
  }

  function clearTimer() {
    if (timerId !== null) {
      clearInterval(timerId)
      timerId = null
    }
  }

  async function trigger() {
    if (isRunning.value) return
    isRunning.value = true
    try {
      await callback()
    } catch (err) {
      if (typeof onError === 'function') {
        onError(err)
      }
    } finally {
      isRunning.value = false
    }
  }

  function startTimer() {
    clearTimer()
    timerId = setInterval(() => {
      if (!isActive.value || isPaused.value) return
      void trigger()
    }, resolveInterval())
  }

  function handleVisibilityChange() {
    if (!isActive.value || !pauseWhenHidden || typeof document === 'undefined') return
    if (document.hidden) {
      isPaused.value = true
      clearTimer()
    } else if (isPaused.value) {
      isPaused.value = false
      if (immediateOnResume) {
        void trigger()
      }
      startTimer()
    }
  }

  function bindVisibility() {
    if (!pauseWhenHidden || visibilityBound || typeof document === 'undefined') return
    document.addEventListener('visibilitychange', handleVisibilityChange)
    visibilityBound = true
  }

  function unbindVisibility() {
    if (!visibilityBound || typeof document === 'undefined') return
    document.removeEventListener('visibilitychange', handleVisibilityChange)
    visibilityBound = false
  }

  function start() {
    if (isActive.value) return
    isActive.value = true
    bindVisibility()

    if (pauseWhenHidden && typeof document !== 'undefined' && document.hidden) {
      isPaused.value = true
      return
    }

    isPaused.value = false
    if (immediate) {
      void trigger()
    }
    startTimer()
  }

  function stop() {
    isActive.value = false
    isPaused.value = false
    clearTimer()
    unbindVisibility()
  }

  function restart(nextIntervalMs) {
    if (nextIntervalMs !== undefined) {
      overrideIntervalMs = nextIntervalMs
    }
    stop()
    start()
  }

  if (getCurrentScope()) {
    onScopeDispose(() => {
      stop()
    })
  }

  return {
    start,
    stop,
    restart,
    trigger,
    isActive: readonly(isActive),
    isRunning: readonly(isRunning),
    isPaused: readonly(isPaused)
  }
}
