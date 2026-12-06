package io.costguard.gateway;

import io.costguard.gateway.config.CostGuardProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(CostGuardProperties.class)
public class CostGuardApplication {

    public static void main(String[] args) {
        SpringApplication.run(CostGuardApplication.class, args);
    }
}
