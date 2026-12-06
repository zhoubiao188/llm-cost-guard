package io.costguard.gateway.config;

import io.costguard.core.MicroUsd;
import io.costguard.core.ModelPrice;
import io.costguard.core.PriceCatalog;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "costguard")
public class CostGuardProperties {

    /** Tenant used when the caller does not send X-Tenant-Id. */
    private String defaultTenant = "anonymous";
    /** Daily budget applied to tenants without an explicit override. */
    private BigDecimal defaultDailyBudgetUsd = new BigDecimal("5.00");
    /** Hard ceiling for one request, checked before any upstream call. */
    private BigDecimal perRequestMaxUsd = new BigDecimal("0.50");
    /** Output tokens reserved when the request does not specify max_tokens. */
    private int reserveOutputTokens = 1024;
    /** Upper bound for the reservation, so a huge max_tokens cannot reserve the whole budget. */
    private int maxReserveOutputTokens = 4096;
    /** Refuse request bodies larger than this instead of buffering them. */
    private int maxBodyBytes = 2 * 1024 * 1024;
    /** Only these paths are metered. */
    private List<String> paths = List.of("/v1/chat/completions");
    /** Per-tenant daily budgets in USD. */
    private Map<String, BigDecimal> tenants = new LinkedHashMap<>();
    /** Optional price overrides/additions. */
    private Map<String, Price> prices = new LinkedHashMap<>();
    /** memory (default) or redis. */
    private String store = "memory";
    private String keyPrefix = "costguard:";
    private long reservationTtlSeconds = 86_400;

    public String getDefaultTenant() {
        return defaultTenant;
    }

    public void setDefaultTenant(String defaultTenant) {
        this.defaultTenant = defaultTenant;
    }

    public BigDecimal getDefaultDailyBudgetUsd() {
        return defaultDailyBudgetUsd;
    }

    public void setDefaultDailyBudgetUsd(BigDecimal defaultDailyBudgetUsd) {
        this.defaultDailyBudgetUsd = defaultDailyBudgetUsd;
    }

    public BigDecimal getPerRequestMaxUsd() {
        return perRequestMaxUsd;
    }

    public void setPerRequestMaxUsd(BigDecimal perRequestMaxUsd) {
        this.perRequestMaxUsd = perRequestMaxUsd;
    }

    public int getReserveOutputTokens() {
        return reserveOutputTokens;
    }

    public void setReserveOutputTokens(int reserveOutputTokens) {
        this.reserveOutputTokens = reserveOutputTokens;
    }

    public int getMaxReserveOutputTokens() {
        return maxReserveOutputTokens;
    }

    public void setMaxReserveOutputTokens(int maxReserveOutputTokens) {
        this.maxReserveOutputTokens = maxReserveOutputTokens;
    }

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public List<String> getPaths() {
        return paths;
    }

    public void setPaths(List<String> paths) {
        this.paths = paths;
    }

    public Map<String, BigDecimal> getTenants() {
        return tenants;
    }

    public void setTenants(Map<String, BigDecimal> tenants) {
        this.tenants = tenants;
    }

    public Map<String, Price> getPrices() {
        return prices;
    }

    public void setPrices(Map<String, Price> prices) {
        this.prices = prices;
    }

    public String getStore() {
        return store;
    }

    public void setStore(String store) {
        this.store = store;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public long getReservationTtlSeconds() {
        return reservationTtlSeconds;
    }

    public void setReservationTtlSeconds(long reservationTtlSeconds) {
        this.reservationTtlSeconds = reservationTtlSeconds;
    }

    public long tenantDailyBudgetMicros(String tenantId) {
        BigDecimal usd = tenants.getOrDefault(tenantId, defaultDailyBudgetUsd);
        return MicroUsd.parse(usd);
    }

    public long perRequestMaxMicros() {
        return MicroUsd.parse(perRequestMaxUsd);
    }

    public PriceCatalog buildCatalog() {
        Map<String, ModelPrice> merged = new LinkedHashMap<>(PriceCatalog.defaults().asMap());
        prices.forEach((model, price) -> merged.put(model, price.toModelPrice(model)));
        return new PriceCatalog(merged);
    }

    public static class Price {
        private BigDecimal input = BigDecimal.ZERO;
        private BigDecimal output = BigDecimal.ZERO;
        private BigDecimal cachedInput = BigDecimal.ZERO;

        public BigDecimal getInput() {
            return input;
        }

        public void setInput(BigDecimal input) {
            this.input = input;
        }

        public BigDecimal getOutput() {
            return output;
        }

        public void setOutput(BigDecimal output) {
            this.output = output;
        }

        public BigDecimal getCachedInput() {
            return cachedInput;
        }

        public void setCachedInput(BigDecimal cachedInput) {
            this.cachedInput = cachedInput;
        }

        public ModelPrice toModelPrice(String model) {
            return new ModelPrice(model, input, output, cachedInput);
        }
    }
}
