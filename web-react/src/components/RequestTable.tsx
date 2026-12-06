import { Clock3, GitBranch, Zap } from 'lucide-react'
import type { LedgerEntry } from '../lib/api'
import { formatTime, formatTokens, formatUsd, shortId } from '../lib/format'

type Props = {
  entries: LedgerEntry[]
}

export default function RequestTable({ entries }: Props) {
  return (
    <section className="panel requests">
      <header className="panel-head">
        <div>
          <span className="eyebrow">RECENT REQUESTS</span>
          <h2>
            <Clock3 size={18} /> 最近调用
          </h2>
        </div>
        <span className="panel-note">{entries.length} 条</span>
      </header>

      {entries.length === 0 ? (
        <div className="empty-state">
          <GitBranch size={22} />
          <p>还没有账本记录。去右侧实验台发起一次调用。</p>
        </div>
      ) : (
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>时间</th>
                <th>租户 / 模型</th>
                <th>类型</th>
                <th>Tokens</th>
                <th>成本</th>
                <th>延迟</th>
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((entry) => (
                <tr key={entry.requestId}>
                  <td className="mono muted">{formatTime(entry.createdAt)}</td>
                  <td>
                    <div className="cell-stack">
                      <strong>{entry.tenantId}</strong>
                      <span className="muted mono">{entry.model}</span>
                    </div>
                  </td>
                  <td>
                    <span className={`type-pill ${entry.stream ? 'stream' : ''}`}>
                      {entry.stream ? <Zap size={11} /> : null}
                      {entry.stream ? 'SSE' : 'JSON'}
                    </span>
                  </td>
                  <td className="mono">
                    {formatTokens(entry.inputTokens)} / {formatTokens(entry.outputTokens)}
                    {entry.cachedInputTokens > 0 && (
                      <span className="cache-tag">cache {formatTokens(entry.cachedInputTokens)}</span>
                    )}
                  </td>
                  <td className="mono">
                    {formatUsd(entry.costMicros)}
                    {entry.estimated && <span className="tag warn mini">估</span>}
                  </td>
                  <td className="mono muted">{entry.latencyMs} ms</td>
                  <td>
                    <span className={`status-pill ${entry.status === 'SETTLED' ? 'settled' : 'failed'}`}>
                      {entry.status === 'SETTLED' ? 'SETTLED' : `FAILED ${entry.httpStatus}`}
                    </span>
                    <span className="request-id mono">{shortId(entry.requestId)}</span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}
