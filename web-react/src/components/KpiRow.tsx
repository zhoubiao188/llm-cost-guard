import { CheckCircle2, Gauge, Timer, Wallet } from 'lucide-react'
import type { BudgetSnapshot, LedgerStats } from '../lib/api'
import { formatPercent, formatUsd, utilization } from '../lib/format'

type Props = {
  totals: LedgerStats
  budgets: BudgetSnapshot[]
}

export default function KpiRow({ totals, budgets }: Props) {
  const totalLimit = budgets.reduce((sum, budget) => sum + budget.limitMicros, 0)
  const totalUsed = budgets.reduce((sum, budget) => sum + budget.usedMicros + budget.reservedMicros, 0)
  const overall = utilization(totalUsed, 0, totalLimit)
  const average = totals.settled > 0 ? totals.costMicros / totals.settled : 0
  const successRate = totals.requests > 0 ? totals.settled / totals.requests : 1

  const cards = [
    {
      label: '今日总成本',
      value: formatUsd(totals.costMicros),
      sub: `${totals.settled} 次调用已按真实 usage 结算`,
      icon: Wallet,
      tone: 'teal',
    },
    {
      label: '预算水位',
      value: formatPercent(overall),
      sub: `${formatUsd(totalUsed)} / ${formatUsd(totalLimit)}`,
      icon: Gauge,
      tone: overall >= 0.85 ? 'rose' : overall >= 0.6 ? 'amber' : 'indigo',
    },
    {
      label: '结算成功率',
      value: formatPercent(successRate),
      sub: `${totals.requests} 请求 · ${totals.failed} 失败`,
      icon: CheckCircle2,
      tone: 'indigo',
    },
    {
      label: '平均单次成本',
      value: formatUsd(Math.round(average)),
      sub: '仅统计已结算请求',
      icon: Timer,
      tone: 'amber',
    },
  ]

  return (
    <section className="kpi-row">
      {cards.map((card) => (
        <article className={`kpi-card tone-${card.tone}`} key={card.label}>
          <div className="kpi-top">
            <span>{card.label}</span>
            <span className="kpi-icon">
              <card.icon size={16} />
            </span>
          </div>
          <strong className="kpi-value mono">{card.value}</strong>
          <span className="kpi-sub">{card.sub}</span>
        </article>
      ))}
    </section>
  )
}
