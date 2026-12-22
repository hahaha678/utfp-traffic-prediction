import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, ref } from 'vue'

const echartsState = vi.hoisted(() => ({
  instances: [],
  initMock: vi.fn()
}))

vi.mock('../../utils/echarts', () => ({
  default: {
    init: (...args) => echartsState.initMock(...args)
  }
}))

import { useECharts } from '../useECharts'

function createMockContainer(width = 600, height = 400) {
  const el = document.createElement('div')
  Object.defineProperty(el, 'clientWidth', { configurable: true, get: () => width })
  Object.defineProperty(el, 'clientHeight', { configurable: true, get: () => height })
  return el
}

describe('useECharts', () => {
  let originalResizeObserver
  let resizeCallback
  let disconnectSpy

  beforeEach(() => {
    echartsState.instances = []
    echartsState.initMock.mockImplementation(() => {
      let disposed = false
      const listeners = {}
      const inst = {
        setOption: vi.fn(),
        resize: vi.fn(),
        dispose: vi.fn(() => {
          disposed = true
        }),
        isDisposed: vi.fn(() => disposed),
        on: vi.fn((event, handler) => {
          listeners[event] = handler
        }),
        emitClick: (params) => listeners.click?.(params)
      }
      echartsState.instances.push(inst)
      return inst
    })

    originalResizeObserver = globalThis.ResizeObserver
    disconnectSpy = vi.fn()
    resizeCallback = null
    globalThis.ResizeObserver = class MockResizeObserver {
      constructor(cb) {
        resizeCallback = cb
      }
      observe() {}
      disconnect() {
        disconnectSpy()
      }
    }
  })

  afterEach(() => {
    globalThis.ResizeObserver = originalResizeObserver
    echartsState.initMock.mockReset()
  })

  it('initializes lazily on setOption, binds onClick, resizes via ResizeObserver, and disposes on scope cleanup', () => {
    const containerRef = ref(createMockContainer(640, 360))
    const onClick = vi.fn()

    const scope = effectScope()
    let chartApi
    scope.run(() => {
      chartApi = useECharts(containerRef, { onClick })
      chartApi.setOption({ title: { text: 'Traffic' } }, true)
    })

    expect(echartsState.initMock).toHaveBeenCalledTimes(1)
    const inst = chartApi.getInstance()
    expect(inst.setOption).toHaveBeenCalledWith({ title: { text: 'Traffic' } }, true, false)

    inst.emitClick({ name: '经十路' })
    expect(onClick).toHaveBeenCalledWith({ name: '经十路' }, inst)

    // 尺寸为 0 时忽略 resize，非 0 时触发 resize
    resizeCallback([{ contentRect: { width: 0, height: 0 } }])
    expect(inst.resize).not.toHaveBeenCalled()

    resizeCallback([{ contentRect: { width: 800, height: 400 } }])
    expect(inst.resize).toHaveBeenCalledTimes(1)

    scope.stop()
    expect(disconnectSpy).toHaveBeenCalledTimes(1)
    expect(inst.dispose).toHaveBeenCalledTimes(1)
    expect(chartApi.getInstance()).toBeNull()
  })

  it('supports reinit with new theme and re-applies last option when requested', () => {
    const containerRef = ref(createMockContainer(500, 300))
    const chartApi = useECharts(containerRef, { theme: 'light' })

    chartApi.setOption({ series: [{ type: 'line', data: [1, 2, 3] }] })
    const firstInst = echartsState.instances[0]
    expect(echartsState.initMock).toHaveBeenLastCalledWith(containerRef.value, 'light', undefined)

    chartApi.reinit('dark', { reapplyOption: true })
    const secondInst = echartsState.instances[1]

    expect(firstInst.dispose).toHaveBeenCalledTimes(1)
    expect(echartsState.initMock).toHaveBeenLastCalledWith(containerRef.value, 'dark', undefined)
    expect(secondInst.setOption).toHaveBeenCalledWith(
      { series: [{ type: 'line', data: [1, 2, 3] }] },
      true
    )

    chartApi.dispose()
  })

  it('falls back to window resize event when ResizeObserver is unavailable', () => {
    globalThis.ResizeObserver = undefined
    const containerRef = ref(createMockContainer(500, 300))
    const chartApi = useECharts(containerRef)

    chartApi.init()
    const inst = chartApi.getInstance()
    window.dispatchEvent(new Event('resize'))
    expect(inst.resize).toHaveBeenCalledTimes(1)

    chartApi.dispose()
    window.dispatchEvent(new Event('resize'))
    expect(inst.resize).toHaveBeenCalledTimes(1)
  })
})
