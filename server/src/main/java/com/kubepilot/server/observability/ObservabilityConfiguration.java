package com.kubepilot.server.observability;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.annotation.EnableScheduling;

import javax.sql.DataSource;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ObservabilityConfiguration {
    @Bean
    public InitializingBean observabilitySchemaInitializer(DataSource dataSource, ObservabilityProperties properties) {
        return () -> {
            if (!properties.isSchemaInitEnabled()) {
                return;
            }
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
                    new ClassPathResource("observability-schema.sql"));
            populator.setContinueOnError(false);
            populator.execute(dataSource);
        };
    }

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService observabilityExecutor() {
        return Executors.newFixedThreadPool(12, runnable -> {
            Thread thread = new Thread(runnable, "kubepilot-observability-worker");
            thread.setDaemon(true);
            return thread;
        });
    }
}
