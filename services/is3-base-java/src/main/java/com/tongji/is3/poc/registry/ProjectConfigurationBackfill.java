package com.tongji.is3.poc.registry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(5)
final class ProjectConfigurationBackfill implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectConfigurationBackfill.class);
    private final ProjectSetupRegistry registry;

    ProjectConfigurationBackfill(ProjectSetupRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void run(ApplicationArguments args) {
        int active = registry.importActiveSnapshots();
        int archived = registry.importArchivedSnapshots();
        if (active + archived > 0) LOG.info("已迁移 {} 个活动配置和 {} 个历史修订", active, archived);
    }
}
