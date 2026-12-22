export const THEME_KEY = 'utfp_dashboard_theme'

export const DEFAULT_SIM_STATUS = Object.freeze({
  running: false,
  intervalSeconds: 5,
  generateAlerts: true,
  ticksExecuted: 0,
  maxTicks: 200,
  totalRecordsInserted: 0,
  totalAlertsCreated: 0,
  trackedSimulatedRecords: 0,
  trackedSimulatedAlerts: 0,
  lastVirtualTime: null,
  lastTickAt: null
})

export const levelText = (l) => (l === 2 ? '拥堵' : l === 1 ? '缓行' : '畅通')

export const levelType = (l) => (l === 2 ? 'danger' : l === 1 ? 'warning' : 'success')

export const levelColor = (l) => (l === 2 ? '#ef4444' : l === 1 ? '#f59e0b' : '#22c55e')

export const loadRatioColor = (ratio) => {
  const val = Number(ratio) || 0
  if (val >= 100) return '#ef4444'
  if (val >= 80) return '#f59e0b'
  return '#22c55e'
}

export function formatVirtualHm(val) {
  if (!val) return '--:--'
  const str = String(val).replace('T', ' ')
  const match = str.match(/\b(\d{2}:\d{2})(?::\d{2})?/)
  if (match) return match[1]
  return str.length >= 16 ? str.slice(11, 16) : '--:--'
}

export function pickMostCongestedStation(stations, district) {
  if (!Array.isArray(stations) || !district) return null
  const candidates = stations.filter((s) => s.district === district)
  if (!candidates.length) return null
  const calcLoad = (s) => {
    const threshold = Number(s.flowThreshold)
    const flow = Number(s.flowCount) || 0
    return threshold > 0 ? flow / threshold : 0
  }
  return [...candidates].sort((a, b) => {
    const levelDiff = (Number(b.congestionLevel) || 0) - (Number(a.congestionLevel) || 0)
    if (levelDiff !== 0) return levelDiff
    const loadDiff = calcLoad(b) - calcLoad(a)
    if (Math.abs(loadDiff) > 1e-9) return loadDiff > 0 ? 1 : -1
    return (Number(b.flowCount) || 0) - (Number(a.flowCount) || 0)
  })[0]
}
