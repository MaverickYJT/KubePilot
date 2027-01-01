package com.kubepilot.server.f2.discovery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class DiscoverySeedRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DiscoverySeedRunner.class);

    private final DiscoveryRuleService ruleService;

    public DiscoverySeedRunner(DiscoveryRuleService ruleService) {
        this.ruleService = ruleService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            ruleService.seedBuiltinRules();
        } catch (Exception ex) {
            log.warn("Failed to seed builtin discovery rules: {}", ex.getMessage());
        }
    }
}
