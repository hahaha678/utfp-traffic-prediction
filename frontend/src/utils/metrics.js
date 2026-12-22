export const MODEL_KEYS = Object.freeze({
  ST_GRU: 'ST_GRU',
  MLP_NN: 'MLP_NN',
  EWMA: 'EWMA'
})

export const METRIC_DEFINITIONS = Object.freeze([
  {
    key: 'mae',
    label: 'MAE',
    unit: '',
    tip: '平均绝对误差（Mean Absolute Error）：预测值与实测值绝对偏差的平均值，单位为辆/h，数值越小说明平均偏差越小。'
  },
  {
    key: 'rmse',
    label: 'RMSE',
    unit: '',
    tip: '均方根误差（Root Mean Square Error）：对大误差更敏感的平方平均开方指标，单位为辆/h，能突出高峰突变时的稳定性。'
  },
  {
    key: 'mape',
    label: 'MAPE',
    unit: '%',
    tip: '平均绝对百分比误差（Mean Absolute Percentage Error）：误差相对于实测流量的百分比，便于跨卡口横向对比精度。'
  }
])

/**
 * 将输入值解析为有限数值；null / undefined / 空串 / NaN / Infinity 均返回 NaN。
 *
 * @param {unknown} value
 * @returns {number}
 */
export function parseMetricNumber(value) {
  if (value === null || value === undefined || value === '') return Number.NaN
  if (typeof value === 'boolean') return Number.NaN
  const num = Number(value)
  return Number.isFinite(num) ? num : Number.NaN
}

/**
 * 格式化误差指标（默认保留 2 位小数），无效值返回占位符 `-`。
 *
 * @param {unknown} value
 * @param {number} [digits=2]
 * @param {string} [fallback='-']
 * @returns {string}
 */
export function formatMetric(value, digits = 2, fallback = '-') {
  const num = parseMetricNumber(value)
  if (Number.isNaN(num)) return fallback
  return num.toFixed(digits)
}

/**
 * 格式化交通流量数值（千分位 + 单位）。
 *
 * @param {unknown} value
 * @param {string} [unit='辆/h']
 * @param {string} [fallback='-']
 * @returns {string}
 */
export function formatFlow(value, unit = '辆/h', fallback = '-') {
  const num = parseMetricNumber(value)
  if (Number.isNaN(num)) return fallback
  const formatted = Math.round(num).toLocaleString('en-US')
  return unit ? `${formatted} ${unit}` : formatted
}

/**
 * 格式化百分比数值（输入为百分数，如 85.2 -> "85.2%"）。
 *
 * @param {unknown} value
 * @param {number} [digits=1]
 * @param {string} [fallback='-']
 * @returns {string}
 */
export function formatPercent(value, digits = 1, fallback = '-') {
  const num = parseMetricNumber(value)
  if (Number.isNaN(num)) return fallback
  return `${num.toFixed(digits)}%`
}

/**
 * 格式化 ISO/后端时间字符串为 `YYYY-MM-DD HH:mm:ss`。
 *
 * @param {unknown} value
 * @param {string} [fallback='-']
 * @returns {string}
 */
export function formatDateTime(value, fallback = '-') {
  if (value === null || value === undefined || value === '') return fallback
  const str = String(value).trim()
  if (!str) return fallback
  return str.replace('T', ' ').slice(0, 19)
}

/**
 * 判断预测结果中 ST_GRU 槽位是否为真实深度学习模型输出（非离线降级、非回退）。
 *
 * @param {object | null | undefined} result
 * @returns {boolean}
 */
export function isStGruActualModel(result) {
  if (!result || result.fallback) return false
  return String(result.stGruModelUsed || '').toUpperCase() === MODEL_KEYS.ST_GRU
}

/**
 * 评估三模型单个误差指标（MAE / RMSE / MAPE）的最优胜出模型（越低越优）。
 *
 * 当 `stGruIsReal` 为 false（ST_GRU 处于回退或离线降级复用槽位）时，
 * `bestKeys` 仍包含所有并列最小值槽位，但 `winner` 会排除回退的 `ST_GRU` 以避免误判为独立胜出模型；
 * 若所有有效槽位均为 ST_GRU 或排除后为空，则回退至 `bestKeys` 判定。
 *
 * @param {{ stGru?: unknown, mlpNn?: unknown, mlp?: unknown, ewma?: unknown }} values
 * @param {{ stGruIsReal?: boolean, epsilon?: number }} [options]
 * @returns {{ bestKeys: string[], winner: 'ST_GRU' | 'MLP_NN' | 'EWMA' | 'TIE' | 'NONE', minVal: number | null }}
 */
export function evaluateThreeModelMetric(values = {}, options = {}) {
  const { stGruIsReal = true, epsilon = 1e-6 } = options
  const mlpInput = values.mlpNn !== undefined ? values.mlpNn : values.mlp

  const candidates = [
    { key: MODEL_KEYS.ST_GRU, val: parseMetricNumber(values.stGru) },
    { key: MODEL_KEYS.MLP_NN, val: parseMetricNumber(mlpInput) },
    { key: MODEL_KEYS.EWMA, val: parseMetricNumber(values.ewma) }
  ].filter((item) => !Number.isNaN(item.val))

  if (!candidates.length) {
    return { bestKeys: [], winner: 'NONE', minVal: null }
  }

  const minVal = Math.min(...candidates.map((item) => item.val))
  const bestKeys = candidates
    .filter((item) => Math.abs(item.val - minVal) < epsilon)
    .map((item) => item.key)

  const effectiveBest = stGruIsReal ? bestKeys : bestKeys.filter((key) => key !== MODEL_KEYS.ST_GRU)

  const winnerPool = effectiveBest.length ? effectiveBest : bestKeys
  const winner = winnerPool.length === 1 ? winnerPool[0] : 'TIE'

  return { bestKeys, winner, minVal }
}

/**
 * 基于三模型对比预测接口返回对象，生成误差指标对比表行数据（MAE / RMSE / MAPE）。
 *
 * @param {object | null | undefined} result
 * @param {{ stGruIsReal?: boolean, digits?: number }} [options]
 * @returns {Array<{
 *   key: string,
 *   label: string,
 *   tip: string,
 *   unit: string,
 *   stGru: string,
 *   mlp: string,
 *   ewma: string,
 *   bestKeys: string[],
 *   winner: 'ST_GRU' | 'MLP_NN' | 'EWMA' | 'TIE' | 'NONE'
 * }>}
 */
export function buildThreeModelMetricsRows(result, options = {}) {
  if (!result || typeof result !== 'object') return []

  const stGruMetrics = result.stGru?.metrics || {}
  const mlpMetrics = result.mlpNn?.metrics || {}
  const ewmaMetrics = result.ewma?.metrics || {}
  const stGruIsReal =
    options.stGruIsReal !== undefined ? Boolean(options.stGruIsReal) : isStGruActualModel(result)
  const digits = options.digits ?? 2

  return METRIC_DEFINITIONS.map((def) => {
    const stGruRaw = stGruMetrics[def.key]
    const mlpRaw = mlpMetrics[def.key]
    const ewmaRaw = ewmaMetrics[def.key]

    const { bestKeys, winner } = evaluateThreeModelMetric(
      { stGru: stGruRaw, mlpNn: mlpRaw, ewma: ewmaRaw },
      { stGruIsReal }
    )

    return {
      key: def.key,
      label: def.label,
      tip: def.tip,
      unit: def.unit,
      stGru: formatMetric(stGruRaw, digits),
      mlp: formatMetric(mlpRaw, digits),
      ewma: formatMetric(ewmaRaw, digits),
      bestKeys,
      winner
    }
  })
}

/**
 * 获取模型名称对应的 Element Plus Tag 类型。
 *
 * @param {unknown} name
 * @returns {'warning' | 'success' | 'primary' | 'info'}
 */
export function getModelTagType(name) {
  const upper = String(name || '').toUpperCase()
  if (upper.includes('FALLBACK')) return 'warning'
  if (upper.includes('ST_GRU') || upper.includes('GRU')) return 'success'
  if (upper.includes('MLP')) return 'primary'
  if (upper.includes('EWMA')) return 'info'
  return 'info'
}

/**
 * 获取误差对比胜出模型的 Tag 类型。
 *
 * @param {string} winner
 * @returns {'success' | 'primary' | 'warning' | 'info'}
 */
export function getWinnerTagType(winner) {
  if (winner === MODEL_KEYS.ST_GRU) return 'success'
  if (winner === MODEL_KEYS.MLP_NN) return 'primary'
  if (winner === MODEL_KEYS.EWMA) return 'warning'
  return 'info'
}

/**
 * 获取误差对比胜出模型的展示标签。
 *
 * @param {string} winner
 * @param {boolean} [fallback=false]
 * @returns {string}
 */
export function getWinnerTagLabel(winner, fallback = false) {
  if (winner === MODEL_KEYS.ST_GRU) return 'ST_GRU'
  if (winner === MODEL_KEYS.MLP_NN) return fallback ? '启发式' : 'MLP_NN'
  if (winner === MODEL_KEYS.EWMA) return 'EWMA'
  if (winner === 'NONE') return '-'
  return '持平'
}
