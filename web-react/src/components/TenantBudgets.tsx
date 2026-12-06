import { useState } from 'react'
import { Check, Database, Pencil, X } from 'lucide-react'
import type { BudgetSnapshot } from '../lib/api'
import { updateBudget } from '../lib/api'
import { formatPercent, formatUsd, toneForUtilization, utilization } from '../lib/format'

type Props = {
  budgets: BudgetSnapshot[]
  onRefresh: () => void
}

export default function TenantBudgets({ budgets, onRefresh }: Props) {
  const [editing, setEditing] = useState<string | null>(null)
  const [draft, setDraft] = useState('')
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const startEdit = (budget: BudgetSnapshot) => {
    setEditing(budget.tenantId)
    setDraft((budget.limitMicros / 1_000_000).toFixed(2))
    setError(null)
  }

  const save = async (tenantId: string) => {
    const usd = Number(draft)
    if (!Number.isFinite(usd) || usd < 0) {
      setError('额度必须是非负数字')
      return
    }
    setSaving(true)
    try {
      await updateBudget(tenantId, usd)
      setEditing(null)
      onRefresh()
    } catch (caught) {
      setError(caught instanceof Error ? caught.message : '更新失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <section className="panel">
      <header className="panel-head">
        <div>
          <span className="eyebrow">TENANT BUDGETS</span>
          <h2>
            <Database size={18} /> 租户预算水位
          </h2>
        </div>
        <span className="panel-note">{budgets.length} 个租户</span>
      </header>

      <div className="budget-list">
        {budgets.map((budget) => {
          const ratio = utilization(budget.usedMicros, budget.reservedMicros, budget.limitMicros)
          const usedRatio = budget.limitMicros > 0 ? budget.usedMicros / budget.limitMicros : 1
          const tone = toneForUtilization(ratio)
          const isEditing = editing === budget.tenantId

          return (
            <article className="budget-item" key={budget.tenantId}>
              <div className="budget-row">
                <div className="budget-name">
                  <span className={`dot tone-${tone}`} />
                  <strong>{budget.tenantId}</strong>
                  {budget.sharedAcrossInstances && <span className="tag">redis 共享</span>}
                </div>
                <div className="budget-numbers mono">
                  <span>{formatPercent(ratio)}</span>
                  <span className="muted">
                    {formatUsd(budget.usedMicros)} / {formatUsd(budget.limitMicros)}
                  </span>
                </div>
              </div>

              <div className={`budget-bar tone-${tone}`}>
                <span className="bar-used" style={{ width: `${Math.min(100, usedRatio * 100)}%` }} />
                <span
                  className="bar-reserved"
                  style={{
                    left: `${Math.min(100, usedRatio * 100)}%`,
                    width: `${Math.max(0, Math.min(100 - usedRatio * 100, ratio * 100 - usedRatio * 100))}%`,
                  }}
                />
              </div>

              <div className="budget-meta">
                <span>
                  已用 <b className="mono">{formatUsd(budget.usedMicros)}</b>
                </span>
                <span>
                  预留 <b className="mono">{formatUsd(budget.reservedMicros)}</b>
                </span>
                <span>
                  剩余 <b className="mono">{formatUsd(Math.max(0, budget.limitMicros - budget.usedMicros - budget.reservedMicros))}</b>
                </span>
                <span className="muted">{budget.requestCount} 次请求</span>

                {!isEditing && (
                  <button className="ghost-button" onClick={() => startEdit(budget)} title="调整日预算">
                    <Pencil size={13} /> 调整
                  </button>
                )}
              </div>

              {isEditing && (
                <div className="budget-editor">
                  <span>$</span>
                  <input
                    autoFocus
                    value={draft}
                    onChange={(event) => setDraft(event.target.value)}
                    inputMode="decimal"
                    aria-label={`${budget.tenantId} 每日预算`}
                  />
                  <button className="icon-button" disabled={saving} onClick={() => save(budget.tenantId)}>
                    <Check size={15} />
                  </button>
                  <button className="icon-button muted" onClick={() => setEditing(null)}>
                    <X size={15} />
                  </button>
                </div>
              )}
            </article>
          )
        })}
      </div>

      {error && <p className="inline-error">{error}</p>}
      <p className="panel-footnote">
        预留额度是请求发出前的“最坏成本”上限；收到 upstream 的 usage 后，按真实 token 结算并退回差额。
      </p>
    </section>
  )
}
