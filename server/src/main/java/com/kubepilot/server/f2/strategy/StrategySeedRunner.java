package com.kubepilot.server.f2.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StrategySeedRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(StrategySeedRunner.class);

    private final StrategyTemplateService templateService;
    private final StrategyMappingService mappingService;

    public StrategySeedRunner(StrategyTemplateService templateService, StrategyMappingService mappingService) {
        this.templateService = templateService;
        this.mappingService = mappingService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            templateService.seedBuiltinTemplates();
        } catch (Exception e) {
            log.warn("strategy builtin template seed failed: {}", e.getMessage());
        }
        try {
            mappingService.seedBuiltinMappings();
        } catch (Exception e) {
            log.warn("strategy builtin mapping seed failed: {}", e.getMessage());
        }
    }
}
