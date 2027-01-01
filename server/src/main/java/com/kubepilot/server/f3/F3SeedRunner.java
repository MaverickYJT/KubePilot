package com.kubepilot.server.f3;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class F3SeedRunner implements ApplicationRunner {
    private final EventCenterService eventCenterService;
    private final EventAlertService eventAlertService;

    public F3SeedRunner(EventCenterService eventCenterService, EventAlertService eventAlertService) {
        this.eventCenterService = eventCenterService;
        this.eventAlertService = eventAlertService;
    }

    @Override
    public void run(ApplicationArguments args) {
        eventCenterService.seedRetention();
        eventAlertService.seedBuiltinRules();
    }
}
