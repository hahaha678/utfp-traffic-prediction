import { describe, expect, it } from 'vitest'
import {
  formatVirtualHm,
  levelColor,
  levelText,
  levelType,
  loadRatioColor,
  pickMostCongestedStation
} from '../dashboardHelpers'

describe('dashboardHelpers', () => {
  it('maps congestion levels to text, tag type, and color', () => {
    expect(levelText(2)).toBe('拥堵')
    expect(levelText(1)).toBe('缓行')
    expect(levelText(0)).toBe('畅通')

    expect(levelType(2)).toBe('danger')
    expect(levelType(1)).toBe('warning')
    expect(levelType(0)).toBe('success')

    expect(levelColor(2)).toBe('#ef4444')
    expect(levelColor(1)).toBe('#f59e0b')
    expect(levelColor(0)).toBe('#22c55e')
  })

  it('maps load ratio thresholds to traffic colors', () => {
    expect(loadRatioColor(105)).toBe('#ef4444')
    expect(loadRatioColor(100)).toBe('#ef4444')
    expect(loadRatioColor(85)).toBe('#f59e0b')
    expect(loadRatioColor(80)).toBe('#f59e0b')
    expect(loadRatioColor(45)).toBe('#22c55e')
    expect(loadRatioColor(null)).toBe('#22c55e')
  })

  it('formats virtual timestamps into HH:mm', () => {
    expect(formatVirtualHm('2026-04-20T08:15:00')).toBe('08:15')
    expect(formatVirtualHm('2026-04-20 17:45:30')).toBe('17:45')
    expect(formatVirtualHm(null)).toBe('--:--')
    expect(formatVirtualHm('')).toBe('--:--')
  })

  it('picks the most congested station in a district by level, load ratio, then flow', () => {
    const stations = [
      { id: 1, district: '历下区', congestionLevel: 1, flowCount: 900, flowThreshold: 1000 },
      { id: 2, district: '历下区', congestionLevel: 2, flowCount: 1100, flowThreshold: 1000 },
      { id: 3, district: '历下区', congestionLevel: 2, flowCount: 1300, flowThreshold: 1000 },
      { id: 4, district: '市中区', congestionLevel: 2, flowCount: 2000, flowThreshold: 1000 }
    ]

    expect(pickMostCongestedStation(stations, '历下区')?.id).toBe(3)
    expect(pickMostCongestedStation(stations, '市中区')?.id).toBe(4)
    expect(pickMostCongestedStation(stations, '高新区')).toBeNull()
    expect(pickMostCongestedStation([], '历下区')).toBeNull()
  })
})
