package com.kubepilot.server.f1;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class F1SeedRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(F1SeedRunner.class);

    private final TemplateService templateService;

    public F1SeedRunner(TemplateService templateService) {
        this.templateService = templateService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            int created = templateService.seedDefaults();
            log.info("F1 observability seed completed (new mappings/templates processed: {})", created);
        } catch (Exception ex) {
            log.warn("F1 seed skipped due to error: {}", ex.getMessage());
        }
    }
}
