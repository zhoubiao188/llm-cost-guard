export function formatUsd(micros: number): string {
  if (!Number.isFinite(micros) || micros < 0) return '—'
  const value = micros / 1_000_000
  if (value === 0) return '$0.00'
  if (value < 0.000001) return '<$0.000001'
  const fixed = value.toFixed(6)
  const trimmed = fixed.replace(/0+$/, '').replace(/\.$/, '')
  const decimals = trimmed.split('.')[1]?.length ?? 0
  return `$${decimals >= 2 ? trimmed : value.toFixed(2)}`
}

export function formatTokens(tokens: number): string {
  if (!Number.isFinite(tokens)) return '—'
  if (tokens >= 1_000_000) return `${(tokens / 1_000_000).toFixed(1)}M`
  if (tokens >= 1_000) return `${(tokens / 1_000).toFixed(1)}k`
  return `${tokens}`
}

export function formatTime(iso: string): string {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleTimeString('zh-CN', { hour12: false })
}

export function formatDateTime(iso: string): string {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleString('zh-CN', { hour12: false })
}

export function utilization(usedMicros: number, reservedMicros: number, limitMicros: number): number {
  if (limitMicros <= 0) return 1
  return Math.min(1, (usedMicros + reservedMicros) / limitMicros)
}

export function toneForUtilization(value: number): 'ok' | 'warn' | 'danger' {
  if (value >= 0.85) return 'danger'
  if (value >= 0.6) return 'warn'
  return 'ok'
}

export function formatPercent(value: number): string {
  return `${(value * 100).toFixed(value >= 0.1 ? 0 : 1)}%`
}

export function shortId(id: string): string {
  return id.length > 12 ? id.slice(0, 8) : id
}
