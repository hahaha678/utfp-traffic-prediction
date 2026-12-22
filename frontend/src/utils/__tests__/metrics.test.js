import { describe, expect, it } from 'vitest'
import {
  MODEL_KEYS,
  buildThreeModelMetricsRows,
  evaluateThreeModelMetric,
  formatDateTime,
  formatFlow,
  formatMetric,
  formatPercent,
  getModelTagType,
  getWinnerTagLabel,
  getWinnerTagType,
  isStGruActualModel,
  parseMetricNumber
} from '../metrics'

describe('metrics utilities', () => {
  describe('evaluateThreeModelMetric', () => {
    it('identifies single lowest-error winner among ST_GRU, MLP_NN, and EWMA', () => {
      expect(
        evaluateThreeModelMetric({ stGru: 11.2, mlpNn: 15.8, ewma: 21.4 }, { stGruIsReal: true })
      ).toEqual({
        bestKeys: [MODEL_KEYS.ST_GRU],
        winner: MODEL_KEYS.ST_GRU,
        minVal: 11.2
      })

      expect(
        evaluateThreeModelMetric({ stGru: 18.5, mlpNn: 12.1, ewma: 19.3 }, { stGruIsReal: true })
      ).toEqual({
        bestKeys: [MODEL_KEYS.MLP_NN],
        winner: MODEL_KEYS.MLP_NN,
        minVal: 12.1
      })

      expect(
        evaluateThreeModelMetric({ stGru: 20.0, mlpNn: 16.5, ewma: 14.2 }, { stGruIsReal: true })
      ).toEqual({
        bestKeys: [MODEL_KEYS.EWMA],
        winner: MODEL_KEYS.EWMA,
        minVal: 14.2
      })
    })

    it('detects ties within epsilon tolerance', () => {
      const res = evaluateThreeModelMetric(
        { stGru: 12.5, mlpNn: 12.5000001, ewma: 18.0 },
        { stGruIsReal: true }
      )
      expect(res.bestKeys).toEqual([MODEL_KEYS.ST_GRU, MODEL_KEYS.MLP_NN])
      expect(res.winner).toBe('TIE')
      expect(res.minVal).toBe(12.5)
    })

    it('excludes fallback ST_GRU slot from winner when tied with MLP_NN', () => {
      const res = evaluateThreeModelMetric(
        { stGru: 14.25, mlpNn: 14.25, ewma: 19.8 },
        { stGruIsReal: false }
      )
      expect(res.bestKeys).toEqual([MODEL_KEYS.ST_GRU, MODEL_KEYS.MLP_NN])
      expect(res.winner).toBe(MODEL_KEYS.MLP_NN)
    })

    it('falls back to ST_GRU when it is the only valid value even if stGruIsReal is false', () => {
      const res = evaluateThreeModelMetric(
        { stGru: 9.5, mlpNn: null, ewma: undefined },
        { stGruIsReal: false }
      )
      expect(res.bestKeys).toEqual([MODEL_KEYS.ST_GRU])
      expect(res.winner).toBe(MODEL_KEYS.ST_GRU)
    })

    it('returns NONE when all values are null, empty, NaN, or Infinity', () => {
      expect(
        evaluateThreeModelMetric({
          stGru: null,
          mlpNn: '',
          ewma: Number.POSITIVE_INFINITY
        })
      ).toEqual({
        bestKeys: [],
        winner: 'NONE',
        minVal: null
      })
    })
  })

  describe('buildThreeModelMetricsRows', () => {
    it('builds MAE, RMSE, MAPE rows for online ST_GRU comparison result', () => {
      const rows = buildThreeModelMetricsRows({
        fallback: false,
        stGruModelUsed: 'ST_GRU',
        stGru: { metrics: { mae: 10.123, rmse: 14.5, mape: 4.8 } },
        mlpNn: { metrics: { mae: 12.4, rmse: 14.5, mape: 6.2 } },
        ewma: { metrics: { mae: 18.9, rmse: 22.1, mape: 4.1 } }
      })

      expect(rows).toHaveLength(3)
      expect(rows[0]).toMatchObject({
        key: 'mae',
        label: 'MAE',
        unit: '',
        stGru: '10.12',
        mlp: '12.40',
        ewma: '18.90',
        winner: MODEL_KEYS.ST_GRU
      })
      expect(rows[1]).toMatchObject({
        key: 'rmse',
        label: 'RMSE',
        winner: 'TIE',
        bestKeys: [MODEL_KEYS.ST_GRU, MODEL_KEYS.MLP_NN]
      })
      expect(rows[2]).toMatchObject({
        key: 'mape',
        label: 'MAPE',
        unit: '%',
        winner: MODEL_KEYS.EWMA
      })
    })

    it('handles fallback mode and empty result gracefully', () => {
      expect(buildThreeModelMetricsRows(null)).toEqual([])

      const rows = buildThreeModelMetricsRows({
        fallback: true,
        stGruModelUsed: 'MLP_NN_FALLBACK',
        stGru: { metrics: { mae: 15, rmse: null, mape: undefined } },
        mlpNn: { metrics: { mae: 15, rmse: 20, mape: '' } },
        ewma: { metrics: { mae: 25, rmse: 22, mape: null } }
      })

      expect(rows[0].winner).toBe(MODEL_KEYS.MLP_NN)
      expect(rows[1].stGru).toBe('-')
      expect(rows[1].winner).toBe(MODEL_KEYS.MLP_NN)
      expect(rows[2].winner).toBe('NONE')
    })
  })

  describe('formatters and tag helpers', () => {
    it('parses and formats metrics, flow, percent, and datetime safely', () => {
      expect(parseMetricNumber('12.34')).toBe(12.34)
      expect(Number.isNaN(parseMetricNumber(''))).toBe(true)
      expect(Number.isNaN(parseMetricNumber(false))).toBe(true)

      expect(formatMetric(0)).toBe('0.00')
      expect(formatMetric(12.345, 1)).toBe('12.3')
      expect(formatMetric(undefined)).toBe('-')

      expect(formatFlow(1580.4)).toBe('1,580 辆/h')
      expect(formatFlow(0)).toBe('0 辆/h')
      expect(formatFlow(null)).toBe('-')

      expect(formatPercent(85.26)).toBe('85.3%')
      expect(formatPercent(null)).toBe('-')

      expect(formatDateTime('2026-04-01T08:15:30.123Z')).toBe('2026-04-01 08:15:30')
      expect(formatDateTime('')).toBe('-')
    })

    it('computes model and winner display helpers', () => {
      expect(isStGruActualModel({ fallback: false, stGruModelUsed: 'ST_GRU' })).toBe(true)
      expect(isStGruActualModel({ fallback: true, stGruModelUsed: 'ST_GRU' })).toBe(false)
      expect(isStGruActualModel({ fallback: false, stGruModelUsed: 'MLP_NN' })).toBe(false)

      expect(getModelTagType('MLP_NN_FALLBACK')).toBe('warning')
      expect(getModelTagType('ST_GRU')).toBe('success')
      expect(getModelTagType('MLP_NN')).toBe('primary')
      expect(getModelTagType('EWMA')).toBe('info')

      expect(getWinnerTagType('ST_GRU')).toBe('success')
      expect(getWinnerTagType('MLP_NN')).toBe('primary')
      expect(getWinnerTagType('EWMA')).toBe('warning')
      expect(getWinnerTagType('TIE')).toBe('info')

      expect(getWinnerTagLabel('MLP_NN', false)).toBe('MLP_NN')
      expect(getWinnerTagLabel('MLP_NN', true)).toBe('启发式')
      expect(getWinnerTagLabel('TIE')).toBe('持平')
      expect(getWinnerTagLabel('NONE')).toBe('-')
    })
  })
})
