package io.costguard.core;

import java.time.Instant;
import java.util.Objects;

/**
 * One settled model call. Costs are kept in micro-USD so that aggregation never
 * suffers from floating point drift.
 */
public record LedgerEntry(
        String requestId,
        String tenantId,
        String agentId,
        String model,
        boolean stream,
        long inputTokens,
        long outputTokens,
        long cachedInputTokens,
        long costMicros,
        boolean estimated,
        Status status,
        int httpStatus,
        long latencyMs,
        Instant createdAt) {

    public enum Status {
        SETTLED,
        FAILED
    }

    public LedgerEntry {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(status, "status");
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public Usage usage() {
        return new Usage(inputTokens, outputTokens, cachedInputTokens, estimated);
    }
}
