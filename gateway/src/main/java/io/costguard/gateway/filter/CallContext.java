package io.costguard.gateway.filter;

import io.costguard.core.ModelPrice;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-request accounting state, shared by the filter and the response decorator. */
final class CallContext {

    private final String requestId;
    private final String reservationId;
    private final String tenantId;
    private final String agentId;
    private final String model;
    private final boolean stream;
    private final long promptEstimate;
    private final long reserveMicros;
    private final ModelPrice price;
    private final long startedAtNanos;
    private final AtomicBoolean finalized = new AtomicBoolean();

    CallContext(String requestId, String reservationId, String tenantId, String agentId, String model,
                boolean stream, long promptEstimate, long reserveMicros, ModelPrice price) {
        this.requestId = requestId;
        this.reservationId = reservationId;
        this.tenantId = tenantId;
        this.agentId = agentId;
        this.model = model;
        this.stream = stream;
        this.promptEstimate = promptEstimate;
        this.reserveMicros = reserveMicros;
        this.price = price;
        this.startedAtNanos = System.nanoTime();
    }

    String requestId() {
        return requestId;
    }

    String reservationId() {
        return reservationId;
    }

    String tenantId() {
        return tenantId;
    }

    String agentId() {
        return agentId;
    }

    String model() {
        return model;
    }

    boolean stream() {
        return stream;
    }

    long promptEstimate() {
        return promptEstimate;
    }

    long reserveMicros() {
        return reserveMicros;
    }

    ModelPrice price() {
        return price;
    }

    long latencyMs() {
        return Math.max(0, (System.nanoTime() - startedAtNanos) / 1_000_000);
    }

    /** Exactly one of settle/release may run for a request. */
    boolean markFinalized() {
        return finalized.compareAndSet(false, true);
    }
}
