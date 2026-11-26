package com.ragsearch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class RagSearchApplication {
    private static final Logger log = LoggerFactory.getLogger(RagSearchApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(RagSearchApplication.class, args);
    }

    @EventListener
    public void ready(ApplicationReadyEvent event) {
        log.info("RAG Search is ready at http://localhost:{}", event.getApplicationContext().getEnvironment().getProperty("local.server.port"));
    }
}
