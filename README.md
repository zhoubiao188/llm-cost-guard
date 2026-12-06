# CostGuard

**给 LLM 调用装一道“先预扣、后结算”的成本闸门。**

Spring Boot 3.5 + Spring Cloud Gateway + React 19 实现的多租户 LLM 成本守卫：请求发出前按最坏情况预扣预算，响应结束后按 provider 返回的真实 `usage` 结算；流式 SSE 通过增量解析最终 usage 块，同样不会漏账。

> 一个 Agent 卡在重试循环里，一晚上烧掉整月预算——这不是假设，而是缺少预算闸门时最常见的生产事故。CostGuard 把“钱”变成网关的一等公民。
>
> 📖 配套实战文章：[Agent 重试 47 次，账单多了 3000 块：Spring Boot 3.5 + Spring Cloud Gateway 给 LLM 调用装预算闸门](https://blog.csdn.net/qwe86314/article/details/171941536)

![CostGuard Dashboard](docs/dashboard.png)

---

## 目录

- [它解决什么问题](#它解决什么问题)
- [架构](#架构)
- [核心设计](#核心设计)
- [快速开始](#快速开始)
- [手工调用](#手工调用)
- [配置](#配置)
- [测试](#测试)
- [代码地图](#代码地图)
- [生产化清单](#生产化清单)
- [License](#license)

---

## 它解决什么问题

多团队共享一套大模型账号时，账单通常长这样：月底总费用暴涨，但没人能说清是哪个租户、哪个 Agent、哪次流式调用烧的钱。

只做事后统计不够。模型调用是异步的、流式的、可能重试的：

- 请求发出前不知道最终要花多少钱；
- 流式响应先吐 token，最后才带 `usage`；
- 上游超时/报错时，预扣的额度必须退回；
- 多个网关副本同时放行，最后一个请求会击穿预算。

CostGuard 在网关上解决这四件事：

1. **预扣**：按 prompt 估算 + `max_tokens` 计算最坏成本，原子地占用租户日预算；
2. **结算**：读取上游 `usage`，用精确 token 数替换预扣，退回差额；
3. **流式对账**：增量解析 SSE，从最后一个 usage 块结算；没有 usage 时按输出文本估算并标记 `estimated=true`；
4. **多副本共享**：Redis + Lua 保证两个网关副本不能同时花掉最后一分钱。

## 架构

```mermaid
flowchart LR
    A[Vue / React / Agent] -->|POST /v1/chat/completions| B[Spring Cloud Gateway]
    B --> C{CostGuardFilter}
    C -->|1. 估算 + 预扣| D[(BudgetStore)]
    D -->|memory / Redis+Lua| D
    C -->|2. 转发| E[LLM Provider / mock-llm]
    E -->|JSON / SSE + usage| C
    C -->|3. 结算 / 释放| D
    C -->|4. 账本| F[(LedgerStore)]
    B -->|/admin/overview| G[React Dashboard]
    F --> G
```

一次请求的时序：

```text
client                gateway                         upstream
  |  POST /v1/chat       |                                |
  |--------------------->| estimate(prompt + max_tokens)  |
  |                      | reserve(tenant, worstCase)     |
  |                      |------------------------------->|
  |                      |<--------- JSON / SSE ----------|
  |                      | parse usage (or estimate)      |
  |                      | settle(reservation, actual)    |
  |<---- body + headers -|                                |
```

非流式响应的成本通过 `X-Cost-Micros` 等响应头返回；流式响应在 `[DONE]` 之后追加一个合法的 SSE 注释帧：

```text
data: [DONE]

: costguard cost_micros=750 estimated=false input_tokens=100 output_tokens=50
```

注释帧会被标准 SSE 客户端忽略，但脚本和 Dashboard 可以据此读到精确成本。

## 核心设计

### 1. 金额用 micro-USD 整数

`1 USD = 1_000_000 micro-USD`。模型单价按“每 1M tokens”存储，于是：

```text
costMicros = tokens × pricePerMillion
```

不需要浮点运算，也不会有聚合误差。缓存命中的 prompt token 按 `cachedInputPerMillion` 单独计价。

### 2. 预扣不是扣款

`reserve()` 只增加 `reservedMicros`，不增加 `usedMicros`。只有拿到真实 usage 后才 `settle()`：

```text
reserved -= hold
used     += actualCost
```

上游 5xx、超时、客户端取消则 `release()`，`reserved` 原样退回。`settle` / `release` 都是幂等的：同一个 reservation 重复调用不会重复扣款。

### 3. 流式的关键是“最后一个 usage 块”

OpenAI 兼容接口在 `stream_options.include_usage=true` 时，会在 `[DONE]` 前发送一个 `choices: []`、只带 `usage` 的块。`SseUsageCollector`：

- 按行累积字节，只在换行后解码，避免多字节 UTF-8 字符被网络分片截断；
- 只解析 `data:` 行，忽略注释、event、retry；
- 记录最终的 `prompt_tokens` / `completion_tokens` / `cached_tokens`；
- 如果 provider 不返回 usage，则用已收到的 delta 文本估算输出 token，并标记 `estimated=true`。

网关的 `NettyWriteResponseFilter` 对 `text/event-stream` 使用的是 `writeAndFlushWith`，而不是 `writeWith`——所以 `CostGuardFilter` 同时覆盖了两条写出路径。流式结算挂在尾部注释帧的完成信号上，而不是 `writeAndFlushWith` 返回的 Mono：后者可能在客户端真正消费 body 之前就完成。

### 4. 并发与多副本

- 单机默认 `InMemoryBudgetStore`：同一租户的所有变更走同一把对象锁，`check + reserve` 原子；
- 多副本使用 `RedisBudgetStore`：预扣是一段 Lua，`used + reserved + amount <= limit` 的判断和 `HINCRBY` 在 Redis 内原子执行；
- 两个副本共享同一个日期键，天然按 UTC 日切。

`RedisBudgetStoreTest` 用两个 store 实例、16 线程、200 次并发预扣验证：限额 1000、每次 10，最终只有 100 次成功。

### 5. 未知模型不是免费

拼错模型名时，价格表回退到保守价（`$5 / $20` 每 1M input/output），并返回 `knownModel=false`。宁可多收，也不能让一个 typo 绕过预算。

### 6. 失败必须释放

上游 500、连接异常、客户端取消，都会释放 reservation 并写一条 `FAILED` 账本记录。否则一次故障就会永久占住额度，直到第二天重置。

## 快速开始

要求：JDK 17+、Maven 3.9+、Node 20+。演示不依赖真实模型 API Key。

```bash
# 1. 构建后端
mvn -DskipTests package

# 2. 启动 mock 上游（8081）和网关（8080）
./scripts/demo.sh

# 3. 另开终端启动 Dashboard
cd web-react
npm install
npm run dev          # http://localhost:5173
```

`demo.sh` 会自动完成：普通调用 → 流式调用 → 预算耗尽拦截 → 上游失败释放，并打印 `/admin/overview` 汇总。

手动启动：

```bash
java -jar mock-llm/target/mock-llm-1.0.0.jar --server.port=8081
UPSTREAM_URI=http://127.0.0.1:8081 \
  java -jar gateway/target/gateway-1.0.0.jar --server.port=8080
```

## 手工调用

```bash
curl -i http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-Tenant-Id: team-alpha' \
  -H 'X-Agent-Id: support-agent' \
  -d '{
    "model": "gpt-4o",
    "max_tokens": 120,
    "messages": [{"role": "user", "content": "解释一下预算守卫"}]
  }'
```

响应头：

```text
X-Cost-Micros: 1043
X-Cost-Usd: $0.001043
X-Input-Tokens: 21
X-Output-Tokens: 99
X-Usage-Estimated: false
X-Budget-Remaining-Micros: 1998957
X-Request-Id: ...
```

流式：

```bash
curl -N http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-Tenant-Id: team-alpha' \
  -d '{
    "model": "gpt-4o",
    "stream": true,
    "stream_options": {"include_usage": true},
    "max_tokens": 60,
    "messages": [{"role": "user", "content": "流式也要计费"}]
  }'
```

预算管理 API：

```bash
curl http://localhost:8080/admin/overview
curl -X PUT http://localhost:8080/admin/budgets/team-alpha \
  -H 'Content-Type: application/json' -d '{"dailyLimitUsd": 3.50}'
curl -X POST http://localhost:8080/admin/ledger/clear
```

## 配置

```yaml
costguard:
  default-tenant: anonymous
  default-daily-budget-usd: 5.00
  per-request-max-usd: 0.50
  reserve-output-tokens: 1024     # 未传 max_tokens 时的预扣输出上限
  max-reserve-output-tokens: 4096 # 预扣封顶，避免一个请求占满全天
  store: memory                   # memory | redis
  paths:
    - /v1/chat/completions
  tenants:
    team-alpha: 2.00
    team-beta: 0.50
  prices:                         # 可选：覆盖/新增模型价格
    my-model:
      input: 1.20
      output: 4.80
      cached-input: 0.12
```

开启 Redis 共享预算：

```bash
COSTGUARD_STORE=redis REDIS_HOST=127.0.0.1 \
  java -jar gateway/target/gateway-1.0.0.jar
```

## 测试

```bash
mvn test
# 35 tests：定价、token 估算、流式解析、预扣/结算、并发、网关集成
```

Redis 多副本测试需要本地 Redis：

```bash
redis-server --port 6379 --daemonize yes
REDIS_IT=true mvn -pl gateway test -Dtest=RedisBudgetStoreTest
```

覆盖的关键场景：

| 场景 | 断言 |
| --- | --- |
| 非流式精确结算 | 120 input / 80 output / 20 cached → 1075 micro-USD |
| 流式 usage 块 | `[DONE]` 后的注释帧包含 `cost_micros=750`，账本同步落账 |
| 流式无 usage | 按输出文本估算，`estimated=true` |
| 预算耗尽 | 返回 429，且上游请求数不增加 |
| 上游 500 | 返回 500，`used` 与 `reserved` 均为 0 |
| 单请求上限 | 预扣超过 `per-request-max-usd` 时返回 402 |
| 并发预扣 | 200 并发、限额 1000、每次 10 → 恰好 100 次成功 |
| Redis 双副本 | 同一预算键下两个实例并发预扣，不超卖 |

## 代码地图

```text
cost-core/
  ModelPrice           # micro-USD 精确计价、缓存价
  TokenEstimator       # 预扣用的依赖-free 估算
  LedgerEntry          # 账本记录
gateway/
  CostGuardFilter      # 预扣、转发、结算、失败释放
  cost/SseUsageCollector
  cost/UsageExtractor
  budget/InMemoryBudgetStore
  budget/RedisBudgetStore   # Lua 原子预扣
  ledger/InMemoryLedgerStore
  web/AdminController  # Dashboard API
mock-llm/              # OpenAI 兼容的确定性上游
web-react/             # React 19 + Vite 控制台
scripts/demo.sh        # 一条命令跑完四类场景
```

## 生产化清单

当前仓库是“可运行、可测试”的完整参考实现，上生产前至少还要：

- 把 `LedgerEntry` 落到 Kafka / ClickHouse / PostgreSQL，内存账本只用于演示；
- 用供应商的真实 tokenizer 替代字符启发式（预扣仍然是估算，结算以 usage 为准）；
- 网关鉴权：`X-Tenant-Id` 不能由客户端随便写，应由 JWT / API Key 解析；
- 定时同步模型价格，给价格变更留审计记录；
- Redis 使用 Sentinel/Cluster，Lua key 加 hash tag，避免集群跨 slot；
- 流式取消、超时、重试策略与 reservation TTL 对齐；
- 对 `X-Cost-Micros` 做指标上报，接入 Prometheus / Grafana 告警。

## License

MIT © 2026 zhoubiao188
