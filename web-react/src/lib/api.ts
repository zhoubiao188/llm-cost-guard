export type BudgetSnapshot = {
  tenantId: string
  day: string
  limitMicros: number
  usedMicros: number
  reservedMicros: number
  requestCount: number
  sharedAcrossInstances: boolean
  updatedAt: string
}

export type LedgerEntry = {
  requestId: string
  tenantId: string
  agentId: string
  model: string
  stream: boolean
  inputTokens: number
  outputTokens: number
  cachedInputTokens: number
  costMicros: number
  estimated: boolean
  status: 'SETTLED' | 'FAILED'
  httpStatus: number
  latencyMs: number
  createdAt: string
}

export type LedgerStats = {
  requests: number
  settled: number
  failed: number
  costMicros: number
  inputTokens: number
  outputTokens: number
}

export type PriceView = {
  model: string
  inputPerMillion: number
  outputPerMillion: number
  cachedInputPerMillion: number
}

export type Settings = {
  store: string
  sharedAcrossInstances: boolean
  defaultTenant: string
  defaultDailyBudgetUsd: number
  perRequestMaxUsd: number
  reserveOutputTokens: number
  maxReserveOutputTokens: number
  meteredPaths: string[]
}

export type Overview = {
  generatedAt: string
  totals: LedgerStats
  budgets: BudgetSnapshot[]
  recent: LedgerEntry[]
  prices: PriceView[]
  settings: Settings
}

export type ChatArgs = {
  tenantId: string
  agentId: string
  model: string
  prompt: string
  maxTokens: number
  stream: boolean
  onDelta?: (text: string) => void
}

export type ChatResult = {
  ok: boolean
  status: number
  text: string
  costMicros: number
  inputTokens: number
  outputTokens: number
  cachedInputTokens: number
  remainingMicros: number
  estimated: boolean
  latencyMs: number
  estimatedReserveMicros: number
  errorCode?: string
  errorMessage?: string
}

const numberHeader = (response: Response, name: string): number => {
  const raw = response.headers.get(name)
  if (raw === null || raw === '') return -1
  const value = Number(raw)
  return Number.isFinite(value) ? value : -1
}

export async function fetchOverview(limit = 40): Promise<Overview> {
  const response = await fetch(`/admin/overview?ledgerLimit=${limit}`, { cache: 'no-store' })
  if (!response.ok) {
    throw new Error(`overview failed: ${response.status}`)
  }
  return (await response.json()) as Overview
}

export async function updateBudget(tenantId: string, dailyLimitUsd: number): Promise<BudgetSnapshot> {
  const response = await fetch(`/admin/budgets/${encodeURIComponent(tenantId)}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ dailyLimitUsd }),
  })
  if (!response.ok) {
    throw new Error(`budget update failed: ${response.status}`)
  }
  return (await response.json()) as BudgetSnapshot
}

export async function clearLedger(): Promise<void> {
  await fetch('/admin/ledger/clear', { method: 'POST' })
}

export async function sendChat(args: ChatArgs): Promise<ChatResult> {
  const started = performance.now()
  const payload: Record<string, unknown> = {
    model: args.model,
    max_tokens: args.maxTokens,
    messages: [{ role: 'user', content: args.prompt }],
  }
  if (args.stream) {
    payload.stream = true
    payload.stream_options = { include_usage: true }
  }

  const response = await fetch('/v1/chat/completions', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-Tenant-Id': args.tenantId,
      'X-Agent-Id': args.agentId,
    },
    body: JSON.stringify(payload),
  })

  const base: ChatResult = {
    ok: response.ok,
    status: response.status,
    text: '',
    costMicros: numberHeader(response, 'X-Cost-Micros'),
    inputTokens: numberHeader(response, 'X-Input-Tokens'),
    outputTokens: numberHeader(response, 'X-Output-Tokens'),
    cachedInputTokens: numberHeader(response, 'X-Cached-Input-Tokens'),
    remainingMicros: numberHeader(response, 'X-Budget-Remaining-Micros'),
    estimated: response.headers.get('X-Usage-Estimated') === 'true',
    estimatedReserveMicros: numberHeader(response, 'X-Estimated-Reserve-Micros'),
    latencyMs: Math.round(performance.now() - started),
  }

  if (!response.ok) {
    const error = (await response.json().catch(() => ({}))) as {
      code?: string
      message?: string
    }
    return {
      ...base,
      ok: false,
      errorCode: error.code ?? `http_${response.status}`,
      errorMessage: error.message ?? '请求被网关拒绝或上游调用失败。',
    }
  }

  if (!args.stream) {
    const data = (await response.json()) as {
      choices?: Array<{ message?: { content?: string } }>
    }
    return { ...base, text: data.choices?.[0]?.message?.content ?? '' }
  }

  const reader = response.body?.getReader()
  if (!reader) {
    return { ...base, ok: false, errorCode: 'stream_unavailable', errorMessage: '浏览器不支持流式响应。' }
  }

  const decoder = new TextDecoder()
  let buffer = ''
  let text = ''
  let costMicros = base.costMicros
  let inputTokens = base.inputTokens
  let outputTokens = base.outputTokens
  let estimated = base.estimated

  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })

    let newline = buffer.indexOf('\n')
    while (newline >= 0) {
      const line = buffer.slice(0, newline).trim()
      buffer = buffer.slice(newline + 1)

      if (line.startsWith('data:')) {
        const data = line.slice(5).trim()
        if (data && data !== '[DONE]') {
          try {
            const chunk = JSON.parse(data) as {
              choices?: Array<{ delta?: { content?: string } }>
            }
            const delta = chunk.choices?.[0]?.delta?.content ?? ''
            if (delta) {
              text += delta
              args.onDelta?.(text)
            }
          } catch {
            // Ignore non-JSON keep-alive frames.
          }
        }
      } else if (line.startsWith(': costguard')) {
        const costMatch = line.match(/cost_micros=(\d+)/)
        const inputMatch = line.match(/input_tokens=(\d+)/)
        const outputMatch = line.match(/output_tokens=(\d+)/)
        const estimatedMatch = line.match(/estimated=(true|false)/)
        if (costMatch) costMicros = Number(costMatch[1])
        if (inputMatch) inputTokens = Number(inputMatch[1])
        if (outputMatch) outputTokens = Number(outputMatch[1])
        if (estimatedMatch) estimated = estimatedMatch[1] === 'true'
      }

      newline = buffer.indexOf('\n')
    }
  }

  return {
    ...base,
    text,
    costMicros,
    inputTokens,
    outputTokens,
    estimated,
    latencyMs: Math.round(performance.now() - started),
  }
}
