/**
 * 轻量级原生 WebSocket + STOMP 1.2 客户端（零第三方依赖），
 * 用于订阅 Spring Boot 后端 /topic/alerts 实时拥堵预警广播。
 */
export function createAlertWsClient({
  onEvent,
  onStatusChange,
  getToken = () => localStorage.getItem('utfp_token') || ''
}) {
  let ws = null
  let closedByUser = false
  let reconnectTimer = null

  function connect() {
    closedByUser = false
    const token = getToken?.() || ''
    if (!token) {
      onStatusChange?.(false)
      return
    }
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    const url = `${proto}//${window.location.host}/ws`

    try {
      ws = new WebSocket(url)
    } catch {
      onStatusChange?.(false)
      scheduleReconnect()
      return
    }

    ws.onopen = () => {
      // 发送携带 JWT 的 STOMP CONNECT 帧
      const currentToken = getToken?.() || ''
      if (!currentToken) {
        onStatusChange?.(false)
        try {
          ws?.close()
        } catch {}
        return
      }
      ws.send(`CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer ${currentToken}\n\n\0`)
    }

    ws.onmessage = (evt) => {
      const raw = String(evt.data || '')
      const frames = raw.split('\0').filter((f) => f.trim().length > 0)
      for (const frame of frames) {
        if (frame.startsWith('CONNECTED')) {
          onStatusChange?.(true)
          ws.send('SUBSCRIBE\nid:sub-alerts\ndestination:/topic/alerts\n\n\0')
        } else if (frame.startsWith('ERROR')) {
          onStatusChange?.(false)
          try {
            ws?.close()
          } catch {}
        } else if (frame.startsWith('MESSAGE')) {
          const idx = frame.indexOf('\n\n')
          if (idx !== -1) {
            const body = frame.slice(idx + 2).trim()
            try {
              onEvent?.(JSON.parse(body))
            } catch {
              // 忽略非 JSON 心跳帧
            }
          }
        }
      }
    }

    ws.onclose = () => {
      onStatusChange?.(false)
      if (!closedByUser && Boolean(getToken?.())) scheduleReconnect()
    }

    ws.onerror = () => {
      onStatusChange?.(false)
    }
  }

  function scheduleReconnect() {
    clearTimeout(reconnectTimer)
    reconnectTimer = setTimeout(() => {
      if (!closedByUser && Boolean(getToken?.())) connect()
    }, 5000)
  }

  function disconnect() {
    closedByUser = true
    clearTimeout(reconnectTimer)
    if (ws && ws.readyState === WebSocket.OPEN) {
      try {
        ws.send('DISCONNECT\n\n\0')
      } catch {}
    }
    try {
      ws?.close()
    } catch {}
    ws = null
  }

  return { connect, disconnect }
}
