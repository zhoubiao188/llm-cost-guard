package io.costguard.gateway.filter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.costguard.core.LedgerEntry;
import io.costguard.core.MicroUsd;
import io.costguard.core.TokenEstimator;
import io.costguard.core.Usage;
import io.costguard.gateway.budget.BudgetSnapshot;
import io.costguard.gateway.budget.BudgetStore;
import io.costguard.gateway.budget.Reservation;
import io.costguard.gateway.config.CostGuardProperties;
import io.costguard.gateway.cost.ChatRequest;
import io.costguard.gateway.cost.CostEstimate;
import io.costguard.gateway.cost.CostEstimator;
import io.costguard.gateway.cost.SseUsageCollector;
import io.costguard.gateway.cost.UsageExtractor;
import io.costguard.gateway.ledger.LedgerStore;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Meters every chat-completions call.
 *
 * <p>Order of operations for one request:
 * <ol>
 *   <li>estimate the worst-case cost and reserve it in the tenant budget;</li>
 *   <li>forward the request (the body is cached so downstream filters can read it);</li>
 *   <li>read the provider's {@code usage} block, settle the hold with the real cost.</li>
 * </ol>
 *
 * <p>Streaming responses cannot receive cost headers after the first byte, so the
 * exact cost is appended as an SSE comment and written to the ledger.
 */
@Component
public class CostGuardFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(CostGuardFilter.class);
    private static final String ATTR_CACHED_BODY = CostGuardFilter.class.getName() + ".cachedBody";
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final String HEADER_TENANT = "X-Tenant-Id";
    private static final String HEADER_AGENT = "X-Agent-Id";
    private static final String HEADER_REQUEST = "X-Request-Id";

    private final CostGuardProperties properties;
    private final CostEstimator estimator;
    private final BudgetStore budgetStore;
    private final LedgerStore ledger;
    private final ObjectMapper objectMapper;

    public CostGuardFilter(CostGuardProperties properties, CostEstimator estimator,
                           BudgetStore budgetStore, LedgerStore ledger, ObjectMapper objectMapper) {
        this.properties = properties;
        this.estimator = estimator;
        this.budgetStore = budgetStore;
        this.ledger = ledger;
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!shouldMeter(exchange)) {
            return chain.filter(exchange);
        }

        String tenantId = header(exchange, HEADER_TENANT, properties.getDefaultTenant());
        String agentId = header(exchange, HEADER_AGENT, "default-agent");
        String requestId = header(exchange, HEADER_REQUEST, UUID.randomUUID().toString());

        return readBody(exchange)
                .flatMap(body -> handle(exchange, chain, tenantId, agentId, requestId, body))
                .onErrorResume(DataBufferLimitException.class, error -> writeError(
                        exchange, HttpStatus.PAYLOAD_TOO_LARGE, "request_body_too_large",
                        "请求体超过 " + properties.getMaxBodyBytes() + " 字节，已被成本网关拒绝。",
                        tenantId, requestId));
    }

    private Mono<Void> handle(ServerWebExchange exchange, GatewayFilterChain chain, String tenantId,
                              String agentId, String requestId, byte[] body) {
        if (body.length == 0) {
            return writeError(exchange, HttpStatus.BAD_REQUEST, "empty_body", "请求体不能为空。",
                    tenantId, requestId);
        }

        ChatRequest chatRequest;
        try {
            chatRequest = objectMapper.readValue(body, ChatRequest.class);
        } catch (Exception error) {
            return writeError(exchange, HttpStatus.BAD_REQUEST, "invalid_json",
                    "无法解析 chat-completions 请求体。", tenantId, requestId);
        }
        if (chatRequest.model() == null || chatRequest.model().isBlank()) {
            return writeError(exchange, HttpStatus.BAD_REQUEST, "missing_model",
                    "请求体必须包含 model 字段。", tenantId, requestId);
        }

        CostEstimate estimate = estimator.estimate(chatRequest);
        long perRequestCap = properties.perRequestMaxMicros();
        if (estimate.reserveMicros() > perRequestCap) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("code", "request_exceeds_single_request_cap");
            details.put("message", "单次请求的预估成本超过上限，已在下游调用前拒绝。");
            details.put("tenantId", tenantId);
            details.put("requestId", requestId);
            details.put("model", estimate.model());
            details.put("estimatedReserveMicros", estimate.reserveMicros());
            details.put("perRequestMaxMicros", perRequestCap);
            return writeJson(exchange, HttpStatus.PAYMENT_REQUIRED, details, Map.of(
                    HEADER_REQUEST, requestId,
                    "X-Estimated-Reserve-Micros", Long.toString(estimate.reserveMicros())));
        }

        String reservationId = UUID.randomUUID().toString();
        long limitMicros = properties.tenantDailyBudgetMicros(tenantId);

        return budgetStore.reserve(tenantId, estimate.reserveMicros(), limitMicros, reservationId)
                .flatMap(reservation -> proceed(exchange, chain, tenantId, agentId, requestId,
                        reservationId, body, estimate, reservation, chatRequest.streaming()));
    }

    private Mono<Void> proceed(ServerWebExchange exchange, GatewayFilterChain chain, String tenantId,
                               String agentId, String requestId, String reservationId, byte[] body,
                               CostEstimate estimate, Reservation reservation, boolean streaming) {
        if (!reservation.granted()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("code", reservation.denyReason());
            details.put("message", "租户今日预算不足；请求未发送到大模型。");
            details.put("tenantId", tenantId);
            details.put("requestId", requestId);
            details.put("model", estimate.model());
            details.put("estimatedReserveMicros", estimate.reserveMicros());
            details.put("remainingMicros", reservation.remainingMicros());
            return writeJson(exchange, HttpStatus.TOO_MANY_REQUESTS, details, Map.of(
                    HEADER_REQUEST, requestId,
                    "X-Budget-Remaining-Micros", Long.toString(reservation.remainingMicros()),
                    "X-Estimated-Reserve-Micros", Long.toString(estimate.reserveMicros()),
                    "Retry-After", "60"));
        }

        CallContext context = new CallContext(requestId, reservationId, tenantId, agentId,
                estimate.model(), streaming, estimate.promptTokens(),
                estimate.reserveMicros(), estimate.price());

        ServerWebExchange mutated = exchange.mutate()
                .request(new CachedBodyRequest(exchange.getRequest(), body))
                .response(new MeteringResponse(exchange.getResponse(), context))
                .build();

        return chain.filter(mutated)
                .onErrorResume(error -> {
                    if (exchange.getResponse().isCommitted()) {
                        log.warn("upstream failed after commit tenant={} request={}: {}",
                                tenantId, requestId, error.toString());
                        return finishFailure(context, HttpStatus.BAD_GATEWAY.value())
                                .then(Mono.error(error));
                    }
                    log.warn("upstream failed tenant={} request={}: {}", tenantId, requestId, error.toString());
                    return finishFailure(context, HttpStatus.BAD_GATEWAY.value())
                            .then(writeError(exchange, HttpStatus.BAD_GATEWAY, "upstream_error",
                                    "上游模型调用失败，预留额度已释放。", tenantId, requestId));
                })
                .doOnCancel(() -> finishFailure(context, 499)
                        .subscribe(ignored -> { }, error -> log.warn("failed to release budget", error)));
    }

    private boolean shouldMeter(ServerWebExchange exchange) {
        if (exchange.getRequest().getMethod() != HttpMethod.POST) {
            return false;
        }
        String path = exchange.getRequest().getPath().value();
        return properties.getPaths().stream().anyMatch(path::equals);
    }

    private Mono<byte[]> readBody(ServerWebExchange exchange) {
        Object cached = exchange.getAttribute(ATTR_CACHED_BODY);
        if (cached instanceof byte[] bytes) {
            return Mono.just(bytes);
        }
        if (cached instanceof DataBuffer buffer) {
            return Mono.fromSupplier(() -> bytesOf(buffer));
        }
        return DataBufferUtils.join(exchange.getRequest().getBody(), properties.getMaxBodyBytes())
                .map(buffer -> {
                    byte[] bytes = readAndRelease(buffer);
                    exchange.getAttributes().put(ATTR_CACHED_BODY, bytes);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0]);
    }

    private Mono<Long> finish(CallContext context, Usage usage, long costMicros,
                              LedgerEntry.Status status, int httpStatus, boolean releaseHold) {
        if (!context.markFinalized()) {
            return Mono.just(-1L);
        }
        ledger.add(new LedgerEntry(context.requestId(), context.tenantId(), context.agentId(),
                context.model(), context.stream(), usage.inputTokens(), usage.outputTokens(),
                usage.cachedInputTokens(), costMicros, usage.estimated(), status, httpStatus,
                context.latencyMs(), Instant.now()));

        Mono<BudgetSnapshot> operation = releaseHold
                ? budgetStore.release(context.tenantId(), context.reservationId())
                : budgetStore.settle(context.tenantId(), context.reservationId(), costMicros);

        return operation
                .map(BudgetSnapshot::remainingMicros)
                .doOnError(error -> log.error("budget store failed tenant={} request={}",
                        context.tenantId(), context.requestId(), error))
                .onErrorReturn(-1L);
    }

    private Mono<Long> finishFailure(CallContext context, int httpStatus) {
        return finish(context, new Usage(0, 0, 0, true), 0, LedgerEntry.Status.FAILED,
                httpStatus, true);
    }

    private void applyCostHeaders(CallContext context, Usage usage, long costMicros,
                                  long remainingMicros, HttpHeaders headers) {
        headers.set("X-Cost-Micros", Long.toString(costMicros));
        headers.set("X-Cost-Usd", MicroUsd.format(costMicros));
        headers.set("X-Usage-Estimated", Boolean.toString(usage.estimated()));
        headers.set("X-Input-Tokens", Long.toString(usage.inputTokens()));
        headers.set("X-Output-Tokens", Long.toString(usage.outputTokens()));
        headers.set("X-Cached-Input-Tokens", Long.toString(usage.cachedInputTokens()));
        headers.set("X-Estimated-Reserve-Micros", Long.toString(context.reserveMicros()));
        headers.set("X-Tenant-Id", context.tenantId());
        headers.set(HEADER_REQUEST, context.requestId());
        headers.set("X-Model", context.model());
        if (remainingMicros >= 0) {
            headers.set("X-Budget-Remaining-Micros", Long.toString(remainingMicros));
        }
    }

    private static byte[] bytesOf(DataBuffer buffer) {
        ByteBuffer view = buffer.toByteBuffer();
        byte[] bytes = new byte[view.remaining()];
        view.get(bytes);
        return bytes;
    }

    private static byte[] readAndRelease(DataBuffer buffer) {
        byte[] bytes = new byte[buffer.readableByteCount()];
        buffer.read(bytes);
        DataBufferUtils.release(buffer);
        return bytes;
    }

    private String header(ServerWebExchange exchange, String name, String fallback) {
        String value = exchange.getRequest().getHeaders().getFirst(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private Mono<Void> writeError(ServerWebExchange exchange, HttpStatus status, String code,
                                  String message, String tenantId, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("tenantId", tenantId);
        body.put("requestId", requestId);
        return writeJson(exchange, status, body, Map.of(HEADER_REQUEST, requestId));
    }

    private Mono<Void> writeJson(ServerWebExchange exchange, HttpStatus status,
                                 Map<String, Object> body, Map<String, String> headers) {
        ServerHttpResponse response = exchange.getResponse();
        if (response.isCommitted()) {
            return Mono.empty();
        }
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        headers.forEach(response.getHeaders()::set);
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(body);
        } catch (Exception error) {
            bytes = "{\"code\":\"internal_error\"}".getBytes(StandardCharsets.UTF_8);
        }
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    @Override
    public int getOrder() {
        return -110;
    }

    /** Decorated request that can be read again by downstream filters. */
    private static final class CachedBodyRequest extends ServerHttpRequestDecorator {

        private final byte[] body;

        private CachedBodyRequest(ServerHttpRequest delegate, byte[] body) {
            super(delegate);
            this.body = body;
        }

        @Override
        public Flux<DataBuffer> getBody() {
            return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(body)));
        }

        @Override
        public HttpHeaders getHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.putAll(super.getHeaders());
            headers.setContentLength(body.length);
            headers.remove(HttpHeaders.TRANSFER_ENCODING);
            // Metering needs the uncompressed bytes, so do not negotiate gzip here.
            headers.set(HttpHeaders.ACCEPT_ENCODING, "identity");
            return HttpHeaders.readOnlyHttpHeaders(headers);
        }
    }

    private final class MeteringResponse extends ServerHttpResponseDecorator {

        private final CallContext context;
        private final java.util.concurrent.atomic.AtomicBoolean writeStarted =
                new java.util.concurrent.atomic.AtomicBoolean();

        private MeteringResponse(ServerHttpResponse delegate, CallContext context) {
            super(delegate);
            this.context = context;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            if (!writeStarted.compareAndSet(false, true)) {
                // The gateway may complete an already written response with an
                // empty publisher; do not meter or touch headers a second time.
                return super.writeWith(body);
            }
            HttpStatusCode statusCode = getStatusCode();
            boolean success = statusCode == null || statusCode.is2xxSuccessful();

            if (!success) {
                return writeBuffered(body, context, false);
            }
            if (context.stream() || isEventStream()) {
                return writeStreaming(body, context);
            }
            return writeBuffered(body, context, true);
        }

        @Override
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
            if (!writeStarted.compareAndSet(false, true)) {
                return super.writeAndFlushWith(body);
            }
            if (context.stream() || isEventStream()) {
                return writeStreamingFlush(body, context);
            }
            return writeBuffered(Flux.from(body).flatMap(inner -> inner), context,
                    getStatusCode() == null || getStatusCode().is2xxSuccessful());
        }

        private boolean isEventStream() {
            MediaType contentType = getHeaders().getContentType();
            return contentType != null && MediaType.TEXT_EVENT_STREAM.includes(contentType);
        }

        private Mono<Void> writeBuffered(Publisher<? extends DataBuffer> body, CallContext context,
                                         boolean success) {
            int status = getStatusCode() == null ? 200 : getStatusCode().value();
            Mono<java.util.Optional<DataBuffer>> joined = DataBufferUtils.join(body, MAX_RESPONSE_BYTES)
                    .map(java.util.Optional::of)
                    .defaultIfEmpty(java.util.Optional.empty());

            return joined
                    .flatMap(maybe -> {
                        if (maybe.isEmpty()) {
                            return writeEmptyBuffered(context, success, status);
                        }
                        byte[] bytes = readAndRelease(maybe.get());
                        Usage usage;
                        long cost;
                        if (success) {
                            JsonNode json = parse(bytes);
                            Optional<Usage> reported = UsageExtractor.extract(json);
                            usage = reported.orElseGet(() -> new Usage(
                                    context.promptEstimate(),
                                    TokenEstimator.estimate(UsageExtractor.extractMessageText(json)),
                                    0, true));
                            cost = context.price().costMicros(usage);
                        } else {
                            usage = new Usage(0, 0, 0, true);
                            cost = 0;
                        }
                        Usage finalUsage = usage;
                        long finalCost = cost;
                        return finish(context, finalUsage, finalCost,
                                success ? LedgerEntry.Status.SETTLED : LedgerEntry.Status.FAILED,
                                status, !success)
                                .flatMap(remaining -> Mono.defer(() -> {
                                    applyCostHeaders(context, finalUsage, finalCost, remaining,
                                            getDelegate().getHeaders());
                                    return super.writeWith(Mono.just(getDelegate().bufferFactory().wrap(bytes)));
                                }));
                    })
                    .onErrorResume(DataBufferLimitException.class, error -> {
                        log.warn("response body too large request={}", context.requestId());
                        return finish(context, new Usage(0, 0, 0, true), 0,
                                LedgerEntry.Status.FAILED, 502, true)
                                .then(Mono.defer(() -> {
                                    getDelegate().setStatusCode(HttpStatus.BAD_GATEWAY);
                                    getDelegate().getHeaders().setContentType(MediaType.APPLICATION_JSON);
                                    byte[] json = "{\"code\":\"response_too_large\"}"
                                            .getBytes(StandardCharsets.UTF_8);
                                    return super.writeWith(Mono.just(
                                            getDelegate().bufferFactory().wrap(json)));
                                }));
                    });
        }

        private Mono<Void> writeEmptyBuffered(CallContext context, boolean success, int status) {
            Usage usage = new Usage(context.promptEstimate(), 0, 0, true);
            long cost = success ? context.price().costMicros(usage) : 0;
            return finish(context, usage, cost,
                    success ? LedgerEntry.Status.SETTLED : LedgerEntry.Status.FAILED,
                    status, !success)
                    .flatMap(remaining -> Mono.defer(() -> {
                        applyCostHeaders(context, usage, cost, remaining, getDelegate().getHeaders());
                        return super.writeWith(Mono.<DataBuffer>empty());
                    }));
        }

        private Mono<Void> writeStreaming(Publisher<? extends DataBuffer> body, CallContext context) {
            SseUsageCollector collector = new SseUsageCollector(objectMapper);
            Flux<DataBuffer> tapped = Flux.from(body).cast(DataBuffer.class).doOnNext(buffer -> {
                try {
                    collector.accept(bytesOf(buffer));
                } catch (RuntimeException error) {
                    log.warn("failed to inspect SSE chunk request={}", context.requestId(), error);
                }
            });

            Flux<DataBuffer> withFooter = Flux.concat(tapped, Mono.defer(() -> {
                DataBuffer footer = streamFooter(collector, context);
                return Mono.just(footer)
                        .doFinally(signal -> settleStream(context, collector, signal));
            }));

            return super.writeWith(withFooter)
                    .doOnCancel(() -> settleStream(context, collector,
                            reactor.core.publisher.SignalType.CANCEL))
                    .doOnError(error -> settleStream(context, collector,
                            reactor.core.publisher.SignalType.ON_ERROR));
        }

        /**
         * SSE responses are written through {@code writeAndFlushWith} by the gateway's
         * NettyWriteResponseFilter, so metering has to hook into that path as well.
         */
        private Mono<Void> writeStreamingFlush(
                Publisher<? extends Publisher<? extends DataBuffer>> body, CallContext context) {
            SseUsageCollector collector = new SseUsageCollector(objectMapper);
            Flux<Publisher<? extends DataBuffer>> tapped = Flux.from(body)
                    .map(inner -> Flux.from(inner).cast(DataBuffer.class).doOnNext(buffer -> {
                        try {
                            collector.accept(bytesOf(buffer));
                        } catch (RuntimeException error) {
                            log.warn("failed to inspect SSE chunk request={}", context.requestId(), error);
                        }
                    }));

            // Settlement is attached to the footer publisher: the writeAndFlushWith
            // Mono can complete before the client has consumed the body, so settling
            // on its completion would run before any chunk has been parsed.
            Mono<Publisher<? extends DataBuffer>> footer = Mono.fromSupplier(() -> {
                DataBuffer buffer = streamFooter(collector, context);
                return Flux.just(buffer)
                        .doFinally(signal -> settleStream(context, collector, signal));
            });
            Flux<Publisher<? extends DataBuffer>> withFooter = tapped.concatWith(footer);

            return super.writeAndFlushWith(withFooter)
                    .doOnCancel(() -> settleStream(context, collector,
                            reactor.core.publisher.SignalType.CANCEL))
                    .doOnError(error -> settleStream(context, collector,
                            reactor.core.publisher.SignalType.ON_ERROR));
        }

        private DataBuffer streamFooter(SseUsageCollector collector, CallContext context) {
            Usage usage = collector.result(context.promptEstimate());
            long cost = context.price().costMicros(usage);
            String footer = "\n: costguard cost_micros=" + cost
                    + " estimated=" + usage.estimated()
                    + " input_tokens=" + usage.inputTokens()
                    + " output_tokens=" + usage.outputTokens() + "\n\n";
            return getDelegate().bufferFactory().wrap(footer.getBytes(StandardCharsets.UTF_8));
        }

        private void settleStream(CallContext context, SseUsageCollector collector,
                                  reactor.core.publisher.SignalType signal) {
            Usage usage = collector.result(context.promptEstimate());
            long cost = context.price().costMicros(usage);
            boolean completed = signal == reactor.core.publisher.SignalType.ON_COMPLETE;
            finish(context, usage, cost,
                    completed ? LedgerEntry.Status.SETTLED : LedgerEntry.Status.FAILED,
                    completed ? 200 : 499, false)
                    .doOnNext(remaining -> log.info(
                            "stream settled request={} tenant={} costMicros={} estimated={} signal={}",
                            context.requestId(), context.tenantId(), cost, usage.estimated(), signal))
                    .subscribe(ignored -> { }, error -> log.error("stream settle failed", error));
        }
    }

    private JsonNode parse(byte[] bytes) {
        try {
            return objectMapper.readTree(bytes);
        } catch (Exception error) {
            return objectMapper.createObjectNode();
        }
    }
}
