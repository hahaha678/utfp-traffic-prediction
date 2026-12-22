import { describe, expect, it } from 'vitest'
import {
  calcPercent,
  clampPercent,
  formatDateTime,
  formatDecimal,
  formatInt,
  formatUptime,
  percentColor,
  toSafeNumber
} from '../monitorUtils'

describe('monitorUtils', () => {
  it('normalizes safe numbers and clamps percentages', () => {
    expect(toSafeNumber(12)).toBe(12)
    expect(toSafeNumber(-5)).toBe(0)
    expect(toSafeNumber('bad')).toBe(0)

    expect(clampPercent(-1)).toBe(0)
    expect(clampPercent(45.678)).toBe(45.68)
    expect(clampPercent(150)).toBe(100)

    expect(calcPercent(25, 100)).toBe(25)
    expect(calcPercent(1, 0)).toBe(0)
  })

  it('returns expected threshold colors', () => {
    expect(percentColor(50, 70, 85)).toBe('#22c55e')
    expect(percentColor(75, 70, 85)).toBe('#f59e0b')
    expect(percentColor(90, 70, 85)).toBe('#ef4444')
  })

  it('formats numbers, uptime, and timestamps cleanly', () => {
    expect(formatInt(null)).toBe('--')
    expect(formatInt('')).toBe('--')
    expect(formatInt(1234.6)).toBe((1235).toLocaleString())

    expect(formatDecimal(undefined)).toBe('--')
    expect(formatDecimal(12.345, 1)).toBe('12.3')

    expect(formatUptime(-1)).toBe('--')
    expect(formatUptime(45)).toBe('45s')
    expect(formatUptime(125)).toBe('2m 5s')
    expect(formatUptime(3665)).toBe('1h 1m 5s')
    expect(formatUptime(90061)).toBe('1d 1h 1m')

    expect(formatDateTime('')).toBe('--')
    expect(formatDateTime('2026-04-12T10:20:30.123Z')).toBe('2026-04-12 10:20:30')
    expect(formatDateTime('2026-04-12T10:20:30+08:00')).toBe('2026-04-12 10:20:30')
  })
})
