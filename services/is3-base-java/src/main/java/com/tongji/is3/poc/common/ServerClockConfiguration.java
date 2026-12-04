package com.tongji.is3.poc.common;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ServerClockConfiguration {
    @Bean
    Clock serverClock() {
        return Clock.systemUTC();
    }
}
