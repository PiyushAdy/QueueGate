package com.queuegate;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class QueueGateApplication {
    public static void main(String[] args) {
        SpringApplication.run(QueueGateApplication.class, args);
    }
}
