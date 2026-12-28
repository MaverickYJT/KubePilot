package com.kubepilot.server.config;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.sql.DataSource;

@Configuration
public class AppConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer jacksonCustomizer() {
        return builder -> builder
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .serializationInclusion(JsonInclude.Include.ALWAYS)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    public WebMvcConfigurer corsConfigurer(AppProperties properties) {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/**")
                        .allowedOrigins(properties.getCorsOrigins().toArray(new String[0]))
                        .allowedMethods("*")
                        .allowedHeaders("*")
                        .allowCredentials(true);
            }
        };
    }

    @Bean
    public DataSource dataSource(Environment environment) {
        String explicitUrl = environment.getProperty("spring.datasource.url");
        String databaseUrl = explicitUrl != null && !explicitUrl.isBlank() ? explicitUrl
                : firstNonBlank(environment.getProperty("DATABASE_URL"), "jdbc:postgresql://localhost:5432/kubepilot");
        String username = explicitUrl != null && !explicitUrl.isBlank()
                ? environment.getProperty("spring.datasource.username")
                : firstNonBlank(environment.getProperty("spring.datasource.username"), "kubepilot");
        String password = environment.getProperty("spring.datasource.password", "");

        String url = databaseUrl.trim();
        if (url.startsWith("postgresql+psycopg://")) {
            url = "jdbc:postgresql://" + url.substring("postgresql+psycopg://".length());
        } else if (url.startsWith("postgresql://")) {
            url = "jdbc:postgresql://" + url.substring("postgresql://".length());
        }

        int schemeEnd = url.indexOf("://");
        int atIndex = schemeEnd >= 0 ? url.indexOf('@', schemeEnd + 3) : -1;
        int slashAfterAt = schemeEnd >= 0 ? url.indexOf('/', schemeEnd + 3) : -1;
        if (atIndex > 0 && (slashAfterAt < 0 || atIndex < slashAfterAt)) {
            String userInfo = url.substring(schemeEnd + 3, atIndex);
            int colon = userInfo.indexOf(':');
            username = decode(colon >= 0 ? userInfo.substring(0, colon) : userInfo);
            if (colon >= 0) {
                password = decode(userInfo.substring(colon + 1));
            }
            url = url.substring(0, schemeEnd + 3) + url.substring(atIndex + 1);
        }

        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        if (url.startsWith("jdbc:h2:")) {
            dataSource.setDriverClassName("org.h2.Driver");
        }
        dataSource.setMaximumPoolSize(10);
        return dataSource;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
