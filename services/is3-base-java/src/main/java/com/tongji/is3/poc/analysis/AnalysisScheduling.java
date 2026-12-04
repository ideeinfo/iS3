package com.tongji.is3.poc.analysis;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "is3.analysis.worker-enabled", havingValue = "true", matchIfMissing = true)
class AnalysisScheduling {}
