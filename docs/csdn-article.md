# Agent 重试 47 次，账单多了 3000 块：Spring Boot 3.5 + Spring Cloud Gateway 给 LLM 调用装预算闸门

> 完整源码（可运行、含 35 个测试）：https://github.com/zhoubiao188/llm-cost-guard
>
> 技术栈：Java 17 · Spring Boot 3.5.16 · Spring Cloud 2025.0.3 · Gateway 4.3.5 · React 19 · Vite 6 · Redis（Lua）

![CostGuard Dashboard](https://cdn.jsdelivr.net/gh/zhoubiao188/llm-cost-guard@main/docs/dashboard.png)

## 一、事故不是“模型太贵”，而是“没有闸门”

先复盘一个很常见的故障形态。

一个客服 Agent 上线后，产品经理给它加了一个“查订单”工具。某天订单服务超时，Agent 拿到 504，按框架默认策略重试；重试又失败，再重试。外层还有一层网关重试。一个用户会话在 10 分钟里发出了 47 次模型请求，每次都带着完整的多轮对话历史。

更糟的是，这个 Agent 不是只服务一个人。20 个并发会话同时卡住，每个会话都在重试。第二天看账单，多了 3000 多块人民币。

这时候再去看监控，能看到 QPS、P99、错误率，唯独看不到“哪个租户、哪个 Agent、哪次请求花了多少钱”。因为**成本不是一个技术指标，它是一条业务账**。

很多团队的第一反应是“在业务代码里加计费”。问题是：

- 模型调用散落在十几个服务里，每个服务都用自己的 SDK；
- 流式调用先返回 token，最后才带 `usage`，业务代码拿到流就返回了；
- 重试发生在框架层、网关层、甚至模型 SDK 内部，业务代码根本不知道重试了几次；
- 真正出事时，第一个该被拦住的地方不是业务服务，而是所有请求的必经之路。

所以，闸门应该装在网关上。

## 二、为什么是 Spring Cloud Gateway

把成本控制放在网关，有三个直接好处。

第一，**它是唯一能同时看到“请求前”和“响应后”的地方**。请求进来时能估算最坏成本，响应结束时能拿到 provider 的 `usage`。

第二，**它不依赖业务语言**。Java 服务、Python 脚本、Node 前端、甚至 Postman，只要走 `/v1/chat/completions`，都会被同一套规则约束。

第三，**它可以先于上游执行**。预算不够时直接返回 429，连模型都不调用。这一点非常重要：事后统计只能告诉你“花了多少”，预扣才能阻止“继续花”。

下面这张图是 CostGuard 的整体结构：

```text
Vue / React / Agent
        │  POST /v1/chat/completions
        ▼
Spring Cloud Gateway
        │
        ├─ CostGuardFilter
        │    1. 解析 model / max_tokens / messages
        │    2. 估算最坏成本，原子预扣租户日预算
        │    3. 转发给上游 LLM
        │    4. 解析 JSON 或 SSE 中的 usage
        │    5. 按真实成本结算 / 失败释放
        │
        ├─ BudgetStore（内存 / Redis + Lua）
        ├─ LedgerStore（演示用内存账本）
        └─ /admin/overview → React Dashboard
        ▼
OpenAI 兼容上游（真实 provider 或 mock-llm）
```

## 三、预扣多少：先算“最坏情况”

预算守卫的核心不是“统计”，而是“占用”。

一个请求还没发出去时，我们不知道它会输出多少 token，但知道两件事：

1. prompt 的 token 数可以估算；
2. 请求带了 `max_tokens`，输出不会超过这个值。

所以预扣金额是：

```text
reserve = estimate(prompt) × inputPrice + min(max_tokens, hardCap) × outputPrice
```

如果请求没带 `max_tokens`，就按配置的 `reserve-output-tokens`（默认 1024）预扣；同时用 `max-reserve-output-tokens`（默认 4096）封顶，避免一个请求把全天预算占满。

这里有一个容易被忽略的细节：**金额不要用 double**。

项目里统一使用 micro-USD 整数：`1 USD = 1_000_000 micro-USD`。模型价格按“每 1M tokens”存储，于是计价公式变成一个非常干净的乘法：

```text
costMicros = tokens × pricePerMillion
```

因为 `tokens / 1_000_000 × price × 1_000_000 = tokens × price`。

`ModelPrice` 的核心方法：

```java
public long costMicros(Usage usage) {
    long cached = Math.min(usage.cachedInputTokens(), usage.inputTokens());
    long uncached = usage.inputTokens() - cached;

    BigDecimal cost = inputPerMillion.multiply(BigDecimal.valueOf(uncached))
            .add(outputPerMillion.multiply(BigDecimal.valueOf(usage.outputTokens())))
            .add(cachedInputPerMillion.multiply(BigDecimal.valueOf(cached)));

    return cost.setScale(0, RoundingMode.HALF_UP).longValueExact();
}
```

缓存命中的 prompt token 按更低的缓存价计算，未命中的按正常输入价，输出按输出价。三者相加，再一次性四舍五入到整数 micro-USD，聚合时不会产生浮点漂移。

## 四、原子预扣：检查与占用必须是同一步

有了金额，下一步是“占住”它。

一个朴素的实现是：

```java
long used = store.getUsed(tenant);
if (used + amount <= limit) {
    store.setUsed(tenant, used + amount);
}
```

这段代码在并发下一定会超卖：两个线程同时读到 `used`，都判断通过，然后各自写入。

单机版用一把对象锁把“检查 + 占用”包在一起：

```java
private synchronized Reservation reserve(long amountMicros, String reservationId) {
    rollover();

    long remaining = Math.max(0, limitMicros - usedMicros - reservedMicros);
    if (amountMicros > limitMicros) {
        return Reservation.denied(reservationId, tenantId, remaining,
                "request_reservation_exceeds_daily_limit");
    }
    if (usedMicros + reservedMicros + amountMicros > limitMicros) {
        return Reservation.denied(reservationId, tenantId, remaining, "daily_budget_exhausted");
    }

    reservedMicros += amountMicros;
    requestCount++;
    holds.put(reservationId, amountMicros);

    return Reservation.granted(reservationId, tenantId, amountMicros,
            Math.max(0, limitMicros - usedMicros - reservedMicros));
}
```

注意 `holds` 里存了每个 reservation 的金额。结算时用它把预扣额度退掉，再按真实成本入账：

```java
private synchronized BudgetSnapshot settle(String reservationId, long actualMicros) {
    rollover();
    Long hold = holds.remove(reservationId);
    if (hold == null) {
        return snapshot();   // 幂等：重复结算不重复扣款
    }
    reservedMicros = Math.max(0, reservedMicros - hold);
    usedMicros += Math.max(0, actualMicros);
    return snapshot();
}
```

这套逻辑在单实例下是安全的。但网关通常不会只有一个副本。

## 五、多副本：把 check-and-reserve 放进 Redis Lua

两个网关副本各自持有一份内存预算，等于有两份额度，最后一定会超卖。

多副本模式使用 Redis，并用一段 Lua 保证“判断 + 预扣”在 Redis 内部原子执行：

```lua
redis.call('HSETNX', key, 'limit', limit)
local storedLimit = tonumber(redis.call('HGET', key, 'limit'))
local used = tonumber(redis.call('HGET', key, 'used') or '0')
local reserved = tonumber(redis.call('HGET', key, 'reserved') or '0')

if used + reserved + amount > storedLimit then
  return '0:' .. storedLimit .. ':' .. used .. ':' .. reserved
end

redis.call('HINCRBY', key, 'reserved', amount)
redis.call('HINCRBY', key, 'requests', 1)
redis.call('HSET', reservationKey, 'amount', amount, 'tenant', tenantId)
redis.call('EXPIRE', key, ttl)
redis.call('EXPIRE', reservationKey, ttl)
```

Key 里带日期，天然完成按天归零；Lua 里的 `used + reserved + amount` 判断和 `HINCRBY` 之间没有其他命令插入，两个副本不可能同时花掉最后一分钱。

测试里专门做了一个双副本并发场景：两个 `RedisBudgetStore` 实例共享同一个 Redis，16 个线程、200 次预扣，每次 10 micro-USD，限额 1000。最后恰好 100 次成功，`reservedMicros == 1000`。

## 六、Filter 主流程：预扣、转发、结算

核心过滤器只做一条主线：

```text
读 body
  → 解析 ChatRequest
  → CostEstimator.estimate()
  → per-request cap 检查
  → BudgetStore.reserve()
  → 转发上游
  → 解析 usage
  → BudgetStore.settle() / release()
  → 写 LedgerEntry
```

关键点在于 body 只能读一次。WebFlux 的请求体是一个流，读完之后下游就拿不到了，所以先缓存字节，再构造一个可以重复读取的 `ServerHttpRequestDecorator`：

```java
private static final class CachedBodyRequest extends ServerHttpRequestDecorator {
    private final byte[] body;

    @Override
    public Flux<DataBuffer> getBody() {
        return Flux.defer(() -> Flux.just(
                DefaultDataBufferFactory.sharedInstance.wrap(body)));
    }

    @Override
    public HttpHeaders getHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(super.getHeaders());
        headers.setContentLength(body.length);
        headers.remove(HttpHeaders.TRANSFER_ENCODING);
        headers.set(HttpHeaders.ACCEPT_ENCODING, "identity");
        return HttpHeaders.readOnlyHttpHeaders(headers);
    }
}
```

`Accept-Encoding: identity` 是为了拿未压缩的响应体做 usage 解析。真实项目里如果必须支持 gzip，就要在解析前解压，或者只依赖上游的 usage 指标。

成功响应会带上这些头：

```text
X-Cost-Micros: 1075
X-Cost-Usd: $0.001075
X-Input-Tokens: 120
X-Output-Tokens: 80
X-Cached-Input-Tokens: 20
X-Usage-Estimated: false
X-Budget-Remaining-Micros: 4998925
```

前端、脚本、网关监控都可以直接读这些头，不需要再查一次账本。

## 七、流式 SSE：账单最容易漏的地方

非流式响应是一个完整 JSON，`usage` 就在里面，解析很简单。

流式响应不一样。OpenAI 兼容接口的 SSE 是一条条 `data:`：

```text
data: {"choices":[{"delta":{"content":"成本"}}]}

data: {"choices":[{"delta":{"content":"守卫"}}]}

data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":50}}

data: [DONE]
```

只有在请求里带了：

```json
{"stream": true, "stream_options": {"include_usage": true}}
```

provider 才会在 `[DONE]` 之前发最后一个只带 `usage` 的块。很多“流式计费”实现就是在这里漏账：业务代码把流直接透传给前端，拿到 `[DONE]` 就结束了，最后一个 usage 块根本没解析。

CostGuard 用 `SseUsageCollector` 做增量解析。它不是把整个响应缓存下来再解析，而是边转发边看：

```java
public void accept(byte[] bytes) {
    carry.write(bytes, 0, bytes.length);
    byte[] buffered = carry.toByteArray();

    int start = 0;
    for (int index = 0; index < buffered.length; index++) {
        if (buffered[index] == '\n') {
            acceptLine(new String(buffered, start, index - start, StandardCharsets.UTF_8));
            start = index + 1;
        }
    }
    carry.reset();
    carry.write(buffered, start, buffered.length - start);
}

public void acceptLine(String line) {
    String trimmed = line.strip();
    if (!trimmed.startsWith("data:")) {
        return;
    }
    String data = trimmed.substring("data:".length()).strip();
    if ("[DONE]".equals(data)) {
        sawDone = true;
        return;
    }
    JsonNode node = mapper.readTree(data);
    UsageExtractor.extract(node).ifPresent(usage -> reportedUsage = usage);
    output.append(UsageExtractor.extractDeltaText(node));
}
```

这里有两个细节值得展开。

### 7.1 不要在 chunk 边界解码 UTF-8

网络分片不保证按字符边界切。一个中文字符占 3 个字节，完全可能被切在两个 DataBuffer 里。

如果每个 chunk 都 `new String(bytes, UTF_8)`，被切断的字符会变成 `�`，输出 token 估算就会偏。

正确做法是：**只按字节找换行，凑齐一整行后再解码**。因为 UTF-8 的多字节序列里不会出现 `0x0A`，所以按 `\n` 切字节是安全的。

测试里专门构造了一个“把‘你’字从中间切开”的分片：

```java
byte[] all = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
        .getBytes(StandardCharsets.UTF_8);
int split = 0;
while ((all[split] & 0xC0) != 0xC0) {
    split++;
}
collector.accept(Arrays.copyOfRange(all, 0, split + 1));
collector.accept(Arrays.copyOfRange(all, split + 1, all.length));

assertThat(collector.outputChars()).isEqualTo(2);
```

### 7.2 流式写出走的是 `writeAndFlushWith`，不是 `writeWith`

这是我在实现时踩得最久的一个坑。

一开始只在 `ServerHttpResponseDecorator` 里覆写了 `writeWith`。非流式响应计费正常，流式响应却完全没有账本记录。

原因在 Spring Cloud Gateway 的 `NettyWriteResponseFilter`：

```java
MediaType contentType = response.getHeaders().getContentType();
return (isStreamingMediaType(contentType)
        ? response.writeAndFlushWith(body.map(Flux::just))
        : response.writeWith(body));
```

`text/event-stream` 走的是 `writeAndFlushWith`。如果不覆写它，整个流式响应会绕过计量逻辑。

所以 `MeteringResponse` 必须同时覆写两条路径：

```java
@Override
public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
    if (!writeStarted.compareAndSet(false, true)) {
        return super.writeWith(body);
    }
    HttpStatusCode statusCode = getStatusCode();
    boolean success = statusCode == null || statusCode.is2xxSuccessful();
    if (!success) {
        return writeBuffered(body, context, false);
    }
    return (context.stream() || isEventStream())
            ? writeStreaming(body, context)
            : writeBuffered(body, context, true);
}

@Override
public Mono<Void> writeAndFlushWith(
        Publisher<? extends Publisher<? extends DataBuffer>> body) {
    if (!writeStarted.compareAndSet(false, true)) {
        return super.writeAndFlushWith(body);
    }
    return writeStreamingFlush(body, context);
}
```

### 7.3 结算不能挂在 `writeAndFlushWith` 的返回 Mono 上

第二个坑更隐蔽。

最开始，流式结算写在返回 Mono 的 `doFinally` 里：

```java
return super.writeAndFlushWith(withFooter)
        .doFinally(signal -> settleStream(...));
```

测试结果：`stream settled ... signal=onComplete`，但 cost 只有 prompt 估算的 25 micro-USD，usage 明明是 750。

日志显示，`writeAndFlushWith` 返回的 Mono 在客户端真正消费 body 之前就完成了。结算跑在第一个 chunk 之前，collector 当然是空的。

修复方式是：**把结算挂到“尾部注释帧”这个 publisher 的完成信号上**。尾部帧一定是整个流最后一个被消费的 publisher，它完成时，前面的 usage 块一定已经解析过了。

```java
Mono<Publisher<? extends DataBuffer>> footer = Mono.fromSupplier(() -> {
    DataBuffer buffer = streamFooter(collector, context);
    return Flux.just(buffer)
            .doFinally(signal -> settleStream(context, collector, signal));
});

return super.writeAndFlushWith(tapped.concatWith(footer))
        .doOnCancel(() -> settleStream(context, collector, SignalType.CANCEL))
        .doOnError(error -> settleStream(context, collector, SignalType.ON_ERROR));
```

流式响应不能在第一个字节发出后再加 header，所以精确成本用 SSE 注释帧回传：

```text
data: [DONE]

: costguard cost_micros=750 estimated=false input_tokens=100 output_tokens=50
```

SSE 客户端会忽略以 `:` 开头的注释行，但脚本和 Dashboard 可以解析它。

### 7.4 `Mono<Void>` + `switchIfEmpty` 的陷阱

调试过程中还遇到一个 Reactor 语义坑。

非流式响应需要把 body 聚合后解析 usage。最初写成：

```java
return DataBufferUtils.join(body)
        .flatMap(buffer -> settleAndWrite(buffer))
        .switchIfEmpty(Mono.defer(this::writeEmpty));
```

结果每个正常响应都会走 `writeEmpty`，然后抛 `UnsupportedOperationException`：`ReadOnlyHttpHeaders.set`。

原因：`settleAndWrite` 返回的是 `Mono<Void>`。`Mono<Void>` 永远不发射元素，只发射完成信号，所以 `flatMap` 之后的结果对 `switchIfEmpty` 来说就是“empty”。

修复方式是用 `Optional` 把“空 body”和“处理完成”区分开：

```java
Mono<Optional<DataBuffer>> joined = DataBufferUtils.join(body, MAX_RESPONSE_BYTES)
        .map(Optional::of)
        .defaultIfEmpty(Optional.empty());

return joined.flatMap(maybe -> maybe.isEmpty()
        ? writeEmptyBuffered(context, success, status)
        : writeBufferedBody(maybe.get(), context, success));
```

这类坑不会在编译期暴露，只会在集成测试里以“响应看起来正常，但服务端日志一直报错”的形式出现。所以项目里保留了 5 个基于 `MockWebServer` 的网关集成测试，覆盖普通响应、流式响应、预算拒绝、上游失败和无 usage 兜底。

## 八、失败、取消、未知模型

### 8.1 上游失败必须释放预扣

如果上游 500、连接超时、客户端取消，而 reservation 不释放，这个租户的额度就会被永久占住，直到第二天重置。

所以 `CostGuardFilter` 对三类终止信号都做了处理：

- `onErrorResume`：上游异常，释放 reservation，写 `FAILED` 账本；
- `doOnCancel`：客户端断开，释放；
- 响应状态非 2xx：按失败处理，成本记 0。

`finish()` 里用 `AtomicBoolean` 保证 `settle` / `release` 只会执行一次：

```java
if (!context.markFinalized()) {
    return Mono.just(-1L);
}
ledger.add(entry);
Mono<BudgetSnapshot> operation = releaseHold
        ? budgetStore.release(context.tenantId(), context.reservationId())
        : budgetStore.settle(context.tenantId(), context.reservationId(), costMicros);
```

### 8.2 未知模型不能按 0 计费

价格表里查不到模型时，最危险的做法是“按 0 处理”，因为一个拼写错误就能绕过预算。

CostGuard 的策略是回退到保守价：

```java
public static final ModelPrice UNKNOWN_FALLBACK =
        ModelPrice.of("__unknown__", "5.00", "20.00", "2.50");
```

同时返回 `knownModel=false`，前端会显示“兜底价”。宁可多收，不能让 typo 免费。

### 8.3 单请求上限

除了租户日预算，还有一个 `per-request-max-usd`。如果一次请求的预扣金额就超过上限，直接返回 402，不调上游。

这个限制可以挡住“把 `max_tokens` 写成 100 万”的误操作，也能挡住被注入的恶意 prompt。

## 九、前端：把成本变成可观测的

Dashboard 用 React 19 + Vite 写，没有引入 UI 组件库，全部是手写 CSS。它每 5 秒拉一次 `/admin/overview`，展示：

- 今日总成本、预算水位、结算成功率、平均单次成本；
- 每个租户的已用 / 预留 / 剩余额度，以及可在线调整的日预算；
- 最近调用的 token、成本、延迟、状态；
- 按模型聚合的成本分布和价格表；
- 一个“成本实验台”，可以直接发起普通或流式调用，实时看到成本头 / SSE 注释帧。

前端解析流式成本的关键代码：

```ts
} else if (line.startsWith(': costguard')) {
  const costMatch = line.match(/cost_micros=(\d+)/)
  const inputMatch = line.match(/input_tokens=(\d+)/)
  const outputMatch = line.match(/output_tokens=(\d+)/)
  if (costMatch) costMicros = Number(costMatch[1])
  if (inputMatch) inputTokens = Number(inputMatch[1])
  if (outputMatch) outputTokens = Number(outputMatch[1])
}
```

这样即使是流式调用，前端也能在 `[DONE]` 之后立刻显示精确成本，而不是等下一次轮询。

## 十、跑起来：一条命令验证四类场景

项目自带一个 OpenAI 兼容的 `mock-llm`，不需要真实 API Key：

```bash
mvn -DskipTests package

# 启动 mock 上游（8081）和网关（8080），自动跑：
# 普通调用 → 流式调用 → 预算耗尽 → 上游失败
./scripts/demo.sh
```

实测输出（截取）：

```text
==> 1. Unary call (team-alpha, gpt-4o)
HTTP/1.1 200 OK
X-Cost-Micros: 840
X-Cost-Usd: $0.00084
X-Usage-Estimated: false
X-Budget-Remaining-Micros: 1999160

==> 2. Streaming call (team-alpha)
: costguard cost_micros=525 estimated=false input_tokens=18 output_tokens=48

==> 3. Budget rejection (team-gamma reduced to 0.000001 USD)
HTTP 429
{"code":"request_reservation_exceeds_daily_limit", ...}

==> 4. Upstream failure releases the hold (team-beta)
HTTP 500
{"error":{"type":"mock_error","message":"mock upstream failure triggered by MOCK_FAIL"}}

==> Overview
{
  "totals": {"requests": 3, "settled": 2, "failed": 1,
             "costMicros": 1365, "inputTokens": 38, "outputTokens": 127},
  "budgets": [
    {"tenantId": "team-alpha", "usedMicros": 1365, "reservedMicros": 0, "limitMicros": 2000000},
    {"tenantId": "team-beta", "usedMicros": 0, "reservedMicros": 0, "limitMicros": 500000}
  ]
}
```

可以重点看两个数：

- `team-alpha` 的 `usedMicros=1365`，正好是两次成功调用的成本之和；
- `team-beta` 失败后 `usedMicros=0`、`reservedMicros=0`，预扣被完整释放。

想压并发，可以再跑：

```bash
./scripts/load-test.sh
# 60 个并发请求后，校验 usedMicros == sum(ledger.costMicros)
```

## 十一、35 个测试都覆盖了什么

```bash
mvn test
# cost-core: 10 tests
# gateway:   25 tests
# total:     35 tests
```

| 场景 | 断言 |
| --- | --- |
| 非流式精确结算 | 120 input / 80 output / 20 cached → 1075 micro-USD |
| 流式 usage 块 | `[DONE]` 后的注释帧包含 `cost_micros=750`，账本同步落账 |
| 流式无 usage | 按输出文本估算，`estimated=true` |
| 预算耗尽 | 429，且上游请求数不增加 |
| 上游 500 | 返回 500，`used` 与 `reserved` 均为 0 |
| 单请求上限 | 预扣超过 `per-request-max-usd` 时返回 402 |
| 并发预扣 | 200 并发、限额 1000、每次 10 → 恰好 100 次成功 |
| Redis 双副本 | 两个实例共享同一预算键，不超卖 |
| UTF-8 分片 | 中文字符被切成两半，仍能正确解析 |

测试不是装饰。上面提到的 `writeAndFlushWith`、`Mono<Void> + switchIfEmpty`、UTF-8 分片，都是先被集成测试抓出来的，再回头改实现。

## 十二、上线前还要做什么

这个仓库是一个“可运行、可测试”的完整参考实现，不是开箱即用的生产系统。上生产前至少还要处理：

1. **账本持久化**：演示用内存账本，生产要落 Kafka / ClickHouse / PostgreSQL；
2. **身份认证**：`X-Tenant-Id` 不能由客户端随便写，必须从 JWT / API Key 解析；
3. **精确 tokenizer**：预扣仍然是字符启发式估算，结算以 provider 的 usage 为准；
4. **价格同步**：模型价格会变，价格表要有版本和审计；
5. **Redis 高可用**：Sentinel / Cluster，Lua 的 key 要加 hash tag，避免跨 slot；
6. **对账任务**：每天把账本与 provider 账单做一次对账，发现漏账；
7. **告警**：预算消耗速率、`estimated=true` 比例、上游失败率都要进 Prometheus。

## 十三、源码

完整代码与 Dashboard 都在这里：

**https://github.com/zhoubiao188/llm-cost-guard**

仓库包含：

- `cost-core`：micro-USD 计价、token 估算、账本模型；
- `gateway`：Spring Cloud Gateway 过滤器、内存/Redis 预算、SSE 对账、Admin API；
- `mock-llm`：OpenAI 兼容的确定性上游，方便本地复现；
- `web-react`：React 19 成本控制台；
- `scripts`：一条命令跑完四类场景 + 并发校验。

如果这篇文章帮你避免了一次“Agent 重试到天亮”的事故，欢迎给仓库点一个 Star。也欢迎在评论区聊聊你们是怎么做 LLM 成本控制的：是按租户、按 Agent、还是按会话？
