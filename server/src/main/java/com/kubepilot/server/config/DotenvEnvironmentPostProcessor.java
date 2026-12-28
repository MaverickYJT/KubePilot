package com.kubepilot.server.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;

public class DotenvEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> values = new LinkedHashMap<>();
        // 仓库根目录 .env 与当前工作目录 .env 均尝试加载，后者优先；系统环境变量优先级最高（addLast）。
        for (Path candidate : List.of(Path.of("..", ".env"), Path.of(".env"))) {
            if (Files.isRegularFile(candidate)) {
                values.putAll(parse(candidate));
            }
        }
        values.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue().toString().isEmpty());
        if (values.isEmpty()) {
            return;
        }
        MutablePropertySources sources = environment.getPropertySources();
        sources.addLast(new MapPropertySource("dotenv", values));
    }

    private Map<String, Object> parse(Path path) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            for (String rawLine : Files.readAllLines(path)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring(7).trim();
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                if ((value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2)
                        || (value.startsWith("'") && value.endsWith("'") && value.length() >= 2)) {
                    value = value.substring(1, value.length() - 1);
                }
                result.put(key, value);
            }
        } catch (IOException ignored) {
            // .env 不可读时忽略，回退到环境变量与默认配置。
        }
        return result;
    }
}
