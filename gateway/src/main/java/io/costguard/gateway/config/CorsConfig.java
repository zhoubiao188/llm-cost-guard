package io.costguard.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

@Configuration
public class CorsConfig {

    @Bean
    public CorsWebFilter corsWebFilter() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.addAllowedOriginPattern("http://localhost:*");
        configuration.addAllowedOriginPattern("http://127.0.0.1:*");
        configuration.addAllowedMethod("*");
        configuration.addAllowedHeader("*");
        configuration.setMaxAge(3600L);
        // The dashboard reads cost numbers from response headers.
        configuration.addExposedHeader("X-Cost-Micros");
        configuration.addExposedHeader("X-Cost-Usd");
        configuration.addExposedHeader("X-Usage-Estimated");
        configuration.addExposedHeader("X-Input-Tokens");
        configuration.addExposedHeader("X-Output-Tokens");
        configuration.addExposedHeader("X-Cached-Input-Tokens");
        configuration.addExposedHeader("X-Budget-Remaining-Micros");
        configuration.addExposedHeader("X-Estimated-Reserve-Micros");
        configuration.addExposedHeader("X-Request-Id");
        configuration.addExposedHeader("X-Tenant-Id");
        configuration.addExposedHeader("X-Model");

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return new CorsWebFilter(source);
    }
}
