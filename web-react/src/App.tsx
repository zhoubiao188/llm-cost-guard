import { useCallback, useEffect, useState } from 'react'
import { Activity, Github, RefreshCw, ShieldCheck } from 'lucide-react'
import type { Overview } from './lib/api'
import { fetchOverview } from './lib/api'
import { formatUsd } from './lib/format'
import KpiRow from './components/KpiRow'
import ModelSpend from './components/ModelSpend'
import Playground from './components/Playground'
import PriceTable from './components/PriceTable'
import RequestTable from './components/RequestTable'
import TenantBudgets from './components/TenantBudgets'

const REPO_URL = 'https://github.com/zhoubiao188/llm-cost-guard'

export default function App() {
  const [overview, setOverview] = useState<Overview | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [refreshing, setRefreshing] = useState(false)

  const load = useCallback(async () => {
    try {
      const data = await fetchOverview(40)
      setOverview(data)
      setError(null)
    } catch (caught) {
      setError(caught instanceof Error ? caught.message : '无法连接 CostGuard Gateway')
    }
  }, [])

  useEffect(() => {
    void load()
    const timer = window.setInterval(() => void load(), 5000)
    return () => window.clearInterval(timer)
  }, [load])

  const refresh = useCallback(() => {
    setRefreshing(true)
    void load().finally(() => setRefreshing(false))
  }, [load])

  return (
    <div className="app">
      <div className="ambient ambient-one" />
      <div className="ambient ambient-two" />

      <header className="topbar">
        <div className="brand">
          <span className="brand-mark">CG</span>
          <div>
            <h1>CostGuard</h1>
            <p>LLM 成本与预算守卫</p>
          </div>
        </div>
        <div className="topbar-meta">
          <span className="live"><Activity size={13} /> Gateway 在线</span>
          {overview && (
            <span className="mono meta-pill">
              {overview.settings.store} store
              {overview.settings.sharedAcrossInstances ? ' · shared' : ' · single'}
            </span>
          )}
          <button className="icon-button" onClick={refresh} title="刷新">
            <RefreshCw size={15} className={refreshing ? 'spin' : ''} />
          </button>
          <a className="icon-button" href={REPO_URL} target="_blank" rel="noreferrer" title="GitHub">
            <Github size={16} />
          </a>
        </div>
      </header>

      {error && (
        <div className="banner error-banner">
          <span>无法读取成本快照：{error}</span>
          <button className="ghost-button" onClick={refresh}>重试</button>
        </div>
      )}

      {!overview ? (
        <main className="shell loading-shell">
          <div className="loading-card">
            <span className="loading-ring" />
            <p>正在连接 CostGuard Gateway…</p>
          </div>
        </main>
      ) : (
        <main className="shell">
          <section className="hero">
            <div className="hero-copy">
              <span className="eyebrow">
                <ShieldCheck size={14} /> PRE-CHARGE &amp; SETTLE
              </span>
              <h2>
                别让一个 Agent 循环，
                <br />
                <em>烧掉整月预算。</em>
              </h2>
              <p>
                在 Spring Cloud Gateway 上给每个租户装一道成本闸门：请求前按最坏情况预扣，
                响应后按 provider 的真实 usage 结算；流式 SSE 也不会漏账。
              </p>
              <div className="hero-tags">
                <span>Spring Boot 3.5</span>
                <span>Spring Cloud Gateway</span>
                <span>Reactor / SSE</span>
                <span>React 19</span>
              </div>
            </div>

            <div className="hero-card">
              <div className="hero-card-head">
                <span>Gateway 配置</span>
                <span className="status-pill settled">LIVE</span>
              </div>
              <div className="hero-line">
                <span>计量路径</span>
                <code>{overview.settings.meteredPaths.join(', ')}</code>
              </div>
              <div className="hero-line">
                <span>日预算默认值</span>
                <b className="mono">{formatUsd(Math.round(overview.settings.defaultDailyBudgetUsd * 1_000_000))}</b>
              </div>
              <div className="hero-line">
                <span>单请求上限</span>
                <b className="mono">{formatUsd(Math.round(overview.settings.perRequestMaxUsd * 1_000_000))}</b>
              </div>
              <div className="hero-line">
                <span>预扣输出 token</span>
                <b className="mono">{overview.settings.reserveOutputTokens}</b>
              </div>
              <div className="hero-line">
                <span>快照时间</span>
                <b className="mono muted">
                  {new Date(overview.generatedAt).toLocaleTimeString('zh-CN', { hour12: false })}
                </b>
              </div>
            </div>
          </section>

          <KpiRow totals={overview.totals} budgets={overview.budgets} />

          <div className="layout layout-primary">
            <TenantBudgets budgets={overview.budgets} onRefresh={refresh} />
            <Playground budgets={overview.budgets} prices={overview.prices} onRefresh={refresh} />
          </div>

          <div className="layout layout-secondary">
            <RequestTable entries={overview.recent} />
            <aside className="side-stack">
              <ModelSpend entries={overview.recent} />
              <PriceTable prices={overview.prices} />
            </aside>
          </div>
        </main>
      )}

      <footer className="footer">
        <span>
          CostGuard · Spring Cloud Gateway + Spring Boot + React
        </span>
        <span className="footer-links">
          <a href={REPO_URL} target="_blank" rel="noreferrer">
            <Github size={13} /> 完整源码
          </a>
          <span className="muted">35 个自动化测试覆盖预扣、结算、流式与并发</span>
        </span>
      </footer>
    </div>
  )
}
