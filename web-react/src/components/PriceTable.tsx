import { CircleDollarSign } from 'lucide-react'
import type { PriceView } from '../lib/api'

type Props = {
  prices: PriceView[]
}

const price = (value: number): string => `$${value.toFixed(2)}`

export default function PriceTable({ prices }: Props) {
  return (
    <section className="panel compact">
      <header className="panel-head">
        <div>
          <span className="eyebrow">PRICE BOOK</span>
          <h2>
            <CircleDollarSign size={18} /> 模型单价
          </h2>
        </div>
        <span className="panel-note">USD / 1M tokens</span>
      </header>

      <div className="price-list">
        {prices.map((item) => {
          const fallback = item.model === '__unknown__'
          return (
            <div className={`price-row ${fallback ? 'fallback' : ''}`} key={item.model}>
              <div className="price-model">
                <span className="mono">{fallback ? 'unknown fallback' : item.model}</span>
                {fallback && <span className="tag warn mini">兜底</span>}
              </div>
              <div className="price-numbers mono">
                <span title="输入">{price(item.inputPerMillion)}</span>
                <span title="输出" className="out">{price(item.outputPerMillion)}</span>
                <span title="缓存输入" className="cached">{price(item.cachedInputPerMillion)}</span>
              </div>
            </div>
          )
        })}
      </div>
      <p className="panel-footnote">
        未知模型不会按 0 计费，而是落到保守兜底价，避免拼错模型名绕过预算。
      </p>
    </section>
  )
}
