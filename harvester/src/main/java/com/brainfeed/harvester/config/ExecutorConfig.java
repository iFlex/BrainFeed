package com.brainfeed.harvester.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class ExecutorConfig {

    @Bean(destroyMethod = "shutdown")
    public ExecutorService fetchExecutor(HarvesterProperties props) {
        return Executors.newFixedThreadPool(
                props.fetchThreadPoolSize(),
                Thread.ofVirtual().name("fetch-", 0).factory()
        );
    }
}
