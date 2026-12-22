import {
  getCurrentInstance,
  getCurrentScope,
  onBeforeUnmount,
  onMounted,
  onScopeDispose,
  shallowRef,
  unref,
  watch
} from 'vue'
import echarts from '../utils/echarts'

/**
 * 通用 ECharts 生命周期与自适应管理 Composable。
 *
 * 特性：
 * - 自动/按需 `echarts.init`，支持 `v-show` / 容器初始尺寸为 0 时在可见后自动 `resize()`；
 * - 优先使用 `ResizeObserver` 监听容器尺寸变化，不支持时自动降级到 `window.resize`；
 * - 支持主题切换与重建（`reinit(theme)`），自动重新绑定 `onClick` 与 `onInit`；
 * - 组件卸载或作用域销毁时自动断开 `ResizeObserver`、解绑事件并调用 `dispose()` 防止内存泄漏。
 *
 * @param {import('vue').Ref<HTMLElement | null>} containerRef 图表容器 DOM Ref
 * @param {object} [options] 可选配置
 * @param {string | object | import('vue').Ref<string | object> | (() => string | object)} [options.theme] ECharts 主题名称或主题对象
 * @param {object} [options.initOptions] 透传给 `echarts.init(dom, theme, initOptions)` 的第三参数
 * @param {boolean} [options.autoResize=true] 是否自动监听容器尺寸并调用 `resize()`
 * @param {(params: any, instance: import('echarts').ECharts) => void} [options.onClick] 图表点击事件回调
 * @param {(instance: import('echarts').ECharts) => void} [options.onInit] 实例每次初始化/重建完成后的回调
 * @returns {{
 *   chartInstance: import('vue').ShallowRef<import('echarts').ECharts | null>,
 *   getInstance: () => import('echarts').ECharts | null,
 *   init: (themeOverride?: string | object) => import('echarts').ECharts | null,
 *   setOption: (option: object, notMerge?: boolean, lazyUpdate?: boolean) => import('echarts').ECharts | null,
 *   resize: (resizeOpts?: object) => void,
 *   reinit: (nextTheme?: string | object, opts?: { reapplyOption?: boolean }) => import('echarts').ECharts | null,
 *   dispose: () => void
 * }}
 */
export function useECharts(containerRef, options = {}) {
  const { theme, initOptions, autoResize = true, onClick, onInit } = options

  const chartInstance = shallowRef(null)
  let resizeObserver = null
  let observedEl = null
  let windowResizeBound = false
  let lastOption = null
  let currentThemeOverride

  function resolveTheme(themeOverride) {
    if (themeOverride !== undefined) return themeOverride
    if (currentThemeOverride !== undefined) return currentThemeOverride
    return typeof theme === 'function' ? theme() : unref(theme)
  }

  function getInstance() {
    const inst = chartInstance.value
    if (!inst) return null
    if (typeof inst.isDisposed === 'function' && inst.isDisposed()) {
      chartInstance.value = null
      return null
    }
    return inst
  }

  function resize(resizeOpts) {
    const inst = getInstance()
    const el = unref(containerRef)
    if (!inst || !el) return
    if (el.clientWidth === 0 && el.clientHeight === 0) return
    inst.resize(resizeOpts)
  }

  function handleWindowResize() {
    resize()
  }

  function unbindResize() {
    if (resizeObserver) {
      resizeObserver.disconnect()
      resizeObserver = null
      observedEl = null
    }
    if (windowResizeBound && typeof window !== 'undefined') {
      window.removeEventListener('resize', handleWindowResize)
      windowResizeBound = false
    }
  }

  function bindResize(el) {
    if (!autoResize || !el) return
    if (typeof ResizeObserver !== 'undefined') {
      if (observedEl === el && resizeObserver) return
      unbindResize()
      resizeObserver = new ResizeObserver((entries) => {
        const entry = entries[0]
        if (entry && entry.contentRect) {
          const { width, height } = entry.contentRect
          if (width <= 0 && height <= 0) return
        }
        resize()
      })
      resizeObserver.observe(el)
      observedEl = el
    } else if (!windowResizeBound && typeof window !== 'undefined') {
      window.addEventListener('resize', handleWindowResize)
      windowResizeBound = true
    }
  }

  function bindInstanceEvents(inst) {
    if (typeof onClick === 'function') {
      inst.on('click', (params) => onClick(params, inst))
    }
    if (typeof onInit === 'function') {
      onInit(inst)
    }
  }

  function init(themeOverride) {
    const el = unref(containerRef)
    if (!el) return null
    const existing = getInstance()
    if (existing) {
      bindResize(el)
      return existing
    }
    if (themeOverride !== undefined) {
      currentThemeOverride = themeOverride
    }
    const resolvedTheme = resolveTheme(themeOverride)
    const inst = echarts.init(el, resolvedTheme, initOptions)
    chartInstance.value = inst
    bindInstanceEvents(inst)
    bindResize(el)
    return inst
  }

  function setOption(option, notMerge = false, lazyUpdate = false) {
    const inst = getInstance() || init()
    if (!inst) return null
    lastOption = option
    inst.setOption(option, notMerge, lazyUpdate)
    return inst
  }

  function disposeInstanceOnly() {
    const inst = getInstance()
    if (inst) {
      inst.dispose()
    }
    chartInstance.value = null
  }

  function reinit(nextTheme, { reapplyOption = false } = {}) {
    if (nextTheme !== undefined) {
      currentThemeOverride = nextTheme
    }
    disposeInstanceOnly()
    const inst = init(nextTheme)
    if (inst && reapplyOption && lastOption) {
      inst.setOption(lastOption, true)
    }
    return inst
  }

  function dispose() {
    unbindResize()
    disposeInstanceOnly()
    lastOption = null
  }

  if (containerRef && typeof containerRef === 'object' && 'value' in containerRef) {
    watch(containerRef, (el, prevEl) => {
      if (prevEl && prevEl !== el) {
        unbindResize()
        disposeInstanceOnly()
      }
      if (el) {
        bindResize(el)
      }
    })
  }

  if (getCurrentInstance()) {
    onMounted(() => {
      const el = unref(containerRef)
      if (el) bindResize(el)
    })
    onBeforeUnmount(() => {
      dispose()
    })
  } else if (getCurrentScope()) {
    onScopeDispose(() => {
      dispose()
    })
  }

  return {
    chartInstance,
    getInstance,
    init,
    setOption,
    resize,
    reinit,
    dispose
  }
}
