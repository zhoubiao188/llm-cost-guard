import { useEffect, useState } from 'react'
import { AlertTriangle, CheckCircle2, Send, Sparkles, TerminalSquare, Zap } from 'lucide-react'
import type { BudgetSnapshot, ChatResult, PriceView } from '../lib/api'
import { sendChat } from '../lib/api'
import { formatTokens, formatUsd } from '../lib/format'

type Props = {
  budgets: BudgetSnapshot[]
  prices: PriceView[]
  onRefresh: () => void
}

const presets = [
  '用三句话解释预扣与结算的区别',
  '写一个 Spring Cloud Gateway 的租户预算过滤器',
  '压测一下：这次请求应该被预算拦下来',
]

export default function Playground({ budgets, prices, onRefresh }: Props) {
  const tenantIds = budgets.map((budget) => budget.tenantId)
  const models = prices.filter((price) => price.model !== '__unknown__').map((price) => price.model)
  const preferredTenant =
    tenantIds.find((tenantId) => tenantId === 'team-alpha') ??
    tenantIds.find((tenantId) => tenantId !== 'anonymous') ??
    tenantIds[0] ??
    'anonymous'
  const preferredModel = models.includes('gpt-4o')
    ? 'gpt-4o'
    : models.includes('mock-gpt')
      ? 'mock-gpt'
      : models[0] ?? 'gpt-4o'

  const [tenant, setTenant] = useState(preferredTenant)
  const [model, setModel] = useState(preferredModel)
  const [maxTokens, setMaxTokens] = useState(120)
  const [prompt, setPrompt] = useState('用三句话解释：为什么 LLM 网关要“先预扣、后结算”？')
  const [stream, setStream] = useState(false)
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<ChatResult | null>(null)
  const [streamText, setStreamText] = useState('')
  const [transportError, setTransportError] = useState<string | null>(null)

  useEffect(() => {
    if (tenantIds.length > 0 && !tenantIds.includes(tenant)) {
      setTenant(tenantIds[0])
    }
  }, [tenant, tenantIds])

  useEffect(() => {
    if (models.length > 0 && !models.includes(model)) {
      setModel(models[0])
    }
  }, [model, models])

  const submit = async () => {
    if (!prompt.trim() || busy) return
    setBusy(true)
    setResult(null)
    setStreamText('')
    setTransportError(null)
    try {
      const response = await sendChat({
        tenantId: tenant,
        agentId: 'dashboard-agent',
        model,
        prompt,
        maxTokens,
        stream,
        onDelta: setStreamText,
      })
      setResult(response)
      if (response.ok) onRefresh()
    } catch (caught) {
      setTransportError(caught instanceof Error ? caught.message : '调用失败')
    } finally {
      setBusy(false)
    }
  }

  const visibleText = streamText || result?.text || ''

  return (
    <section className="panel playground">
      <header className="panel-head">
        <div>
          <span className="eyebrow">PLAYGROUND</span>
          <h2>
            <Sparkles size={18} /> 成本实验台
          </h2>
        </div>
        <span className="panel-note">所有请求经过 CostGuard</span>
      </header>

      <div className="playground-grid">
        <label>
          <span>租户</span>
          <select value={tenant} onChange={(event) => setTenant(event.target.value)}>
            {tenantIds.map((tenantId) => (
              <option key={tenantId} value={tenantId}>
                {tenantId}
              </option>
            ))}
          </select>
        </label>
        <label>
          <span>模型</span>
          <select value={model} onChange={(event) => setModel(event.target.value)}>
            {models.map((modelName) => (
              <option key={modelName} value={modelName}>
                {modelName}
              </option>
            ))}
          </select>
        </label>
        <label>
          <span>max_tokens</span>
          <input
            type="number"
            min={16}
            max={4096}
            value={maxTokens}
            onChange={(event) => setMaxTokens(Number(event.target.value))}
          />
        </label>
      </div>

      <textarea
        className="prompt-box"
        rows={4}
        value={prompt}
        onChange={(event) => setPrompt(event.target.value)}
        placeholder="输入一段 prompt，观察成本、token 与预算余量如何变化"
      />

      <div className="preset-row">
        {presets.map((preset) => (
          <button key={preset} className="chip" onClick={() => setPrompt(preset)}>
            {preset}
          </button>
        ))}
        <button className="chip danger-chip" onClick={() => setPrompt('MOCK_FAIL')}>
          <AlertTriangle size={12} /> 触发上游失败
        </button>
      </div>

      <div className="playground-actions">
        <label className="switch">
          <input type="checkbox" checked={stream} onChange={(event) => setStream(event.target.checked)} />
          <span className="switch-track" />
          <span className="switch-label">
            <Zap size={13} /> 流式 SSE
          </span>
        </label>
        <span className="hint">
          请求前按 max_tokens 预扣，响应后按 usage 结算
        </span>
        <button className="primary-button" disabled={busy || !prompt.trim()} onClick={submit}>
          {busy ? '调用中…' : '发起调用'}
          <Send size={15} />
        </button>
      </div>

      {transportError && <p className="inline-error">{transportError}</p>}

      {result && result.ok && (
        <div className="result-card">
          <div className="result-head">
            <span className="status-pill settled">
              <CheckCircle2 size={12} /> 已结算
            </span>
            <strong className="mono">{formatUsd(result.costMicros)}</strong>
            {result.estimated && <span className="tag warn">估算值</span>}
            <span className="muted mono">{result.latencyMs} ms</span>
          </div>
          <div className="metric-chips">
            {result.inputTokens >= 0 && (
              <span>输入 <b className="mono">{formatTokens(result.inputTokens)}</b></span>
            )}
            {result.outputTokens >= 0 && (
              <span>输出 <b className="mono">{formatTokens(result.outputTokens)}</b></span>
            )}
            {result.cachedInputTokens > 0 && (
              <span>缓存 <b className="mono">{formatTokens(result.cachedInputTokens)}</b></span>
            )}
            {result.remainingMicros >= 0 && (
              <span>预算剩余 <b className="mono">{formatUsd(result.remainingMicros)}</b></span>
            )}
            {result.estimatedReserveMicros >= 0 && (
              <span>预扣 <b className="mono">{formatUsd(result.estimatedReserveMicros)}</b></span>
            )}
          </div>
          <pre className="result-body">{visibleText || '（空响应）'}</pre>
        </div>
      )}

      {result && !result.ok && (
        <div className="error-card">
          <div className="error-head">
            <AlertTriangle size={15} />
            <span>网关拒绝了这次调用</span>
            <span className="mono">{result.status}</span>
          </div>
          <p className="mono">{result.errorCode}</p>
          <p>{result.errorMessage}</p>
          {result.remainingMicros >= 0 && (
            <p className="muted mono">剩余预算：{formatUsd(result.remainingMicros)}</p>
          )}
        </div>
      )}

      {!result && busy && visibleText && (
        <div className="result-card">
          <div className="result-head">
            <span className="status-pill streaming">
              <TerminalSquare size={12} /> 流式接收中
            </span>
          </div>
          <pre className="result-body">{visibleText}</pre>
        </div>
      )}
    </section>
  )
}
