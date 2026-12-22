import { beforeEach, describe, expect, it, vi } from 'vitest'

const stompState = vi.hoisted(() => ({
  lastConfig: null,
  lastInstance: null,
  constructorCalls: 0,
  subscriptionUnsubscribe: vi.fn()
}))

vi.mock('@stomp/stompjs', () => {
  const ReconnectionTimeMode = {
    LINEAR: 0,
    EXPONENTIAL: 1
  }

  class MockClient {
    constructor(config) {
      stompState.constructorCalls += 1
      stompState.lastConfig = config
      this.config = config
      this.brokerURL = config.brokerURL
      this.connectHeaders = config.connectHeaders || {}
      this.active = false
      this.activate = vi.fn(() => {
        this.active = true
      })
      this.deactivate = vi.fn(async () => {
        this.active = false
      })
      this.subscribe = vi.fn(() => ({
        unsubscribe: stompState.subscriptionUnsubscribe
      }))
      stompState.lastInstance = this
    }
  }

  return {
    Client: MockClient,
    ReconnectionTimeMode
  }
})

import { ReconnectionTimeMode } from '@stomp/stompjs'
import { createAlertWsClient } from '../wsClient'

describe('wsClient (createAlertWsClient)', () => {
  beforeEach(() => {
    stompState.lastConfig = null
    stompState.lastInstance = null
    stompState.constructorCalls = 0
    stompState.subscriptionUnsubscribe.mockReset()
    localStorage.clear()
  })

  it('configures 10s bidirectional heartbeats and exponential backoff on connect', () => {
    const onStatusChange = vi.fn()
    const ws = createAlertWsClient({
      getToken: () => 'jwt-token-123',
      onStatusChange
    })

    ws.connect()

    expect(stompState.constructorCalls).toBe(1)
    expect(stompState.lastConfig.heartbeatIncoming).toBe(10000)
    expect(stompState.lastConfig.heartbeatOutgoing).toBe(10000)
    expect(stompState.lastConfig.reconnectDelay).toBe(2000)
    expect(stompState.lastConfig.maxReconnectDelay).toBe(30000)
    expect(stompState.lastConfig.reconnectTimeMode).toBe(ReconnectionTimeMode.EXPONENTIAL)
    expect(stompState.lastInstance.connectHeaders).toEqual({
      Authorization: 'Bearer jwt-token-123'
    })
    expect(stompState.lastInstance.activate).toHaveBeenCalledTimes(1)
  })

  it('does not activate when token is missing', () => {
    const onStatusChange = vi.fn()
    const ws = createAlertWsClient({
      getToken: () => '',
      onStatusChange
    })

    ws.connect()

    expect(stompState.constructorCalls).toBe(0)
    expect(onStatusChange).toHaveBeenCalledWith(false)
  })

  it('subscribes to /topic/alerts and dispatches valid JSON messages', () => {
    const onEvent = vi.fn()
    const onStatusChange = vi.fn()
    const ws = createAlertWsClient({
      getToken: () => 'token-abc',
      onEvent,
      onStatusChange
    })

    ws.connect()
    stompState.lastConfig.onConnect()

    expect(onStatusChange).toHaveBeenCalledWith(true)
    expect(stompState.lastInstance.subscribe).toHaveBeenCalledWith(
      '/topic/alerts',
      expect.any(Function),
      { id: 'sub-alerts' }
    )

    const messageCallback = stompState.lastInstance.subscribe.mock.calls[0][1]
    messageCallback({ body: JSON.stringify({ eventType: 'ALERT_CREATED', stationId: 7 }) })
    messageCallback({ body: '   ' })
    messageCallback({ body: 'not-valid-json' })

    expect(onEvent).toHaveBeenCalledTimes(1)
    expect(onEvent).toHaveBeenCalledWith({ eventType: 'ALERT_CREATED', stationId: 7 })
  })

  it('deactivates in beforeConnect when token is cleared', async () => {
    let token = 'initial-token'
    const onStatusChange = vi.fn()
    const ws = createAlertWsClient({
      getToken: () => token,
      onStatusChange
    })

    ws.connect()
    token = ''
    await stompState.lastConfig.beforeConnect()

    expect(onStatusChange).toHaveBeenCalledWith(false)
    expect(stompState.lastInstance.deactivate).toHaveBeenCalledTimes(1)
  })

  it('unsubscribes and deactivates cleanly on disconnect', () => {
    const onStatusChange = vi.fn()
    const ws = createAlertWsClient({
      getToken: () => 'token-xyz',
      onStatusChange
    })

    ws.connect()
    stompState.lastConfig.onConnect()
    ws.disconnect()

    expect(stompState.subscriptionUnsubscribe).toHaveBeenCalledTimes(1)
    expect(stompState.lastInstance.deactivate).toHaveBeenCalledTimes(1)
    expect(onStatusChange).toHaveBeenLastCalledWith(false)
  })
})
