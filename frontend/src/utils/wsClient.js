import { Client, ReconnectionTimeMode } from '@stomp/stompjs'

const INITIAL_RECONNECT_DELAY_MS = 2000
const MAX_RECONNECT_DELAY_MS = 30000
const HEARTBEAT_INTERVAL_MS = 10000

/**
 * 基于 @stomp/stompjs 的 WebSocket + STOMP 客户端，
 * 用于订阅 Spring Boot 后端 /topic/alerts 实时拥堵预警广播。
 * 启用双向 10s 心跳保活（与后端 WebSocketConfig 对齐）与指数退避重连（2s -> 30s 上限，连接成功后自动重置）。
 */
export function createAlertWsClient({
  onEvent,
  onStatusChange,
  getToken = () => localStorage.getItem('utfp_token') || ''
} = {}) {
  let client = null
  let subscription = null
  let closedByUser = false

  function buildBrokerUrl() {
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    return `${proto}//${window.location.host}/ws`
  }

  function clearSubscription() {
    if (subscription) {
      try {
        subscription.unsubscribe()
      } catch {
        // 连接已断开时忽略取消订阅异常
      }
      subscription = null
    }
  }

  function ensureClient() {
    if (client) return client
    client = new Client({
      brokerURL: buildBrokerUrl(),
      heartbeatIncoming: HEARTBEAT_INTERVAL_MS,
      heartbeatOutgoing: HEARTBEAT_INTERVAL_MS,
      reconnectDelay: INITIAL_RECONNECT_DELAY_MS,
      maxReconnectDelay: MAX_RECONNECT_DELAY_MS,
      reconnectTimeMode: ReconnectionTimeMode.EXPONENTIAL,
      debug: () => {},
      beforeConnect: async () => {
        const currentToken = getToken?.() || ''
        if (closedByUser || !currentToken) {
          onStatusChange?.(false)
          if (client?.active) {
            await client.deactivate()
          }
          return
        }
        client.brokerURL = buildBrokerUrl()
        client.connectHeaders = {
          Authorization: `Bearer ${currentToken}`
        }
      },
      onConnect: () => {
        onStatusChange?.(true)
        clearSubscription()
        subscription = client.subscribe(
          '/topic/alerts',
          (message) => {
            const body = message?.body ? String(message.body).trim() : ''
            if (!body) return
            try {
              onEvent?.(JSON.parse(body))
            } catch {
              // 忽略非 JSON 消息体
            }
          },
          { id: 'sub-alerts' }
        )
      },
      onDisconnect: () => {
        clearSubscription()
        onStatusChange?.(false)
      },
      onStompError: () => {
        clearSubscription()
        onStatusChange?.(false)
        if (!getToken?.() && client?.active) {
          void client.deactivate()
        }
      },
      onWebSocketError: () => {
        onStatusChange?.(false)
      },
      onWebSocketClose: () => {
        clearSubscription()
        onStatusChange?.(false)
        if ((closedByUser || !getToken?.()) && client?.active) {
          void client.deactivate()
        }
      }
    })
    return client
  }

  function connect() {
    closedByUser = false
    const token = getToken?.() || ''
    if (!token) {
      onStatusChange?.(false)
      return
    }
    const stompClient = ensureClient()
    stompClient.connectHeaders = {
      Authorization: `Bearer ${token}`
    }
    stompClient.activate()
  }

  function disconnect() {
    closedByUser = true
    clearSubscription()
    if (client) {
      void client.deactivate()
    }
    onStatusChange?.(false)
  }

  return { connect, disconnect }
}
