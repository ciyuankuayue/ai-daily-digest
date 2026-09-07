package com.bupt.aidigest;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling   // M2 定时调度开关，先开着
public class AiDailyDigestApplication {
    public static void main(String[] args) {
        SpringApplication.run(AiDailyDigestApplication.class, args);
    }
}
