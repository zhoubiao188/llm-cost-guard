package io.costguard.gateway.budget;

/**
 * Result of trying to reserve budget for one in-flight request.
 *
 * <p>The reservation is a hold, not a charge: it is settled with the real usage
 * when the upstream response completes, or released when the call fails.
 */
public record Reservation(
        String id,
        String tenantId,
        long reservedMicros,
        boolean granted,
        long remainingMicros,
        String denyReason) {

    public static Reservation granted(String id, String tenantId, long reservedMicros, long remainingAfter) {
        return new Reservation(id, tenantId, reservedMicros, true, remainingAfter, null);
    }

    public static Reservation denied(String id, String tenantId, long remaining, String reason) {
        return new Reservation(id, tenantId, 0, false, remaining, reason);
    }
}
