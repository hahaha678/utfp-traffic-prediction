import { ElMessage } from 'element-plus'

export function toSafeNumber(val) {
  const n = Number(val)
  return Number.isFinite(n) && n >= 0 ? n : 0
}

export function clampPercent(val) {
  const n = Number(val)
  if (!Number.isFinite(n) || n <= 0) return 0
  return Math.min(100, Number(n.toFixed(2)))
}

export function calcPercent(part, total) {
  const p = Number(part)
  const t = Number(total)
  if (!Number.isFinite(p) || !Number.isFinite(t) || t <= 0) return 0
  return clampPercent((p / t) * 100)
}

export function percentColor(pct, warnThreshold = 70, dangerThreshold = 85) {
  if (pct >= dangerThreshold) return '#ef4444'
  if (pct >= warnThreshold) return '#f59e0b'
  return '#22c55e'
}

export function formatInt(val) {
  if (val === null || val === undefined || val === '') return '--'
  const num = Number(val)
  if (!Number.isFinite(num)) return '--'
  return Math.round(num).toLocaleString()
}

export function formatDecimal(val, digits = 1) {
  if (val === null || val === undefined || val === '') return '--'
  const num = Number(val)
  if (!Number.isFinite(num)) return '--'
  return num.toFixed(digits)
}

export function formatUptime(seconds) {
  const sec = Number(seconds)
  if (!Number.isFinite(sec) || sec < 0) return '--'
  const total = Math.floor(sec)
  const days = Math.floor(total / 86400)
  const hours = Math.floor((total % 86400) / 3600)
  const mins = Math.floor((total % 3600) / 60)
  const remSec = total % 60
  if (days > 0) return `${days}d ${hours}h ${mins}m`
  if (hours > 0) return `${hours}h ${mins}m ${remSec}s`
  if (mins > 0) return `${mins}m ${remSec}s`
  return `${remSec}s`
}

export function formatDateTime(val) {
  if (!val) return '--'
  const str = String(val).replace('T', ' ')
  return str.replace(/(\.\d+)?([+-]\d{2}:?\d{2}|Z)$/, '').slice(0, 19)
}

export async function copyTraceId(traceId) {
  if (!traceId) return
  const text = String(traceId)
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
    } else {
      const textarea = document.createElement('textarea')
      textarea.value = text
      textarea.style.position = 'fixed'
      textarea.style.left = '-9999px'
      document.body.appendChild(textarea)
      textarea.select()
      document.execCommand('copy')
      document.body.removeChild(textarea)
    }
    ElMessage.success(`已复制 TraceId: ${text}`)
  } catch {
    ElMessage.warning(`复制失败，请手动复制：${text}`)
  }
}
