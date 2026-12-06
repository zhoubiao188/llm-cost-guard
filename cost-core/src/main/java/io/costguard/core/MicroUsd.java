package io.costguard.core;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Micro-USD formatting helpers (1 USD = 1_000_000 micro-USD). */
public final class MicroUsd {

    public static final long ONE_USD = 1_000_000L;

    private MicroUsd() {
    }

    public static long parse(String usd) {
        return new BigDecimal(usd).movePointRight(6).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    public static long parse(BigDecimal usd) {
        return usd.movePointRight(6).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    /** "$0.012345" with trailing zeros removed, but never fewer than two decimals. */
    public static String format(long micros) {
        BigDecimal value = BigDecimal.valueOf(micros).movePointLeft(6).setScale(6, RoundingMode.UNNECESSARY);
        String plain = value.stripTrailingZeros().toPlainString();
        int dot = plain.indexOf('.');
        int decimals = dot < 0 ? 0 : plain.length() - dot - 1;
        if (decimals >= 2) {
            return "$" + plain;
        }
        return "$" + value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    public static double toUsd(long micros) {
        return micros / (double) ONE_USD;
    }
}
