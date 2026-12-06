import { BarChart3 } from 'lucide-react'
import type { LedgerEntry } from '../lib/api'
import { formatUsd } from '../lib/format'

type Props = {
  entries: LedgerEntry[]
}

export default function ModelSpend({ entries }: Props) {
  const aggregated = new Map<string, { costMicros: number; requests: number }>()
  for (const entry of entries) {
    const current = aggregated.get(entry.model) ?? { costMicros: 0, requests: 0 }
    current.costMicros += entry.costMicros
    current.requests += 1
    aggregated.set(entry.model, current)
  }

  const rows = [...aggregated.entries()]
    .sort((a, b) => b[1].costMicros - a[1].costMicros)
    .slice(0, 6)
  const max = rows[0]?.[1].costMicros ?? 0

  return (
    <section className="panel compact">
      <header className="panel-head">
        <div>
          <span className="eyebrow">COST BY MODEL</span>
          <h2>
            <BarChart3 size={18} /> 模型成本分布
          </h2>
        </div>
      </header>

      {rows.length === 0 ? (
        <p className="muted small">暂无数据，发起一次调用后显示。</p>
      ) : (
        <div className="model-spend">
          {rows.map(([model, data]) => (
            <div className="spend-row" key={model}>
              <div className="spend-label">
                <span className="mono">{model}</span>
                <span className="muted mono">{formatUsd(data.costMicros)}</span>
              </div>
              <div className="spend-track">
                <span style={{ width: `${max > 0 ? Math.max(4, (data.costMicros / max) * 100) : 4}%` }} />
              </div>
              <span className="spend-count muted">{data.requests} req</span>
            </div>
          ))}
        </div>
      )}
    </section>
  )
}
