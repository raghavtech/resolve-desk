package com.resolvedesk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class ResolveDeskApplication {
    private static final Logger log = LoggerFactory.getLogger(ResolveDeskApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(ResolveDeskApplication.class, args);
    }

    @EventListener
    public void ready(ApplicationReadyEvent event) {
        log.info("ResolveDesk is ready at http://localhost:{}", event.getApplicationContext().getEnvironment().getProperty("local.server.port"));
    }
}
