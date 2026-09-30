package com.travelrewards.rewards;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * scanBasePackages includes com.travelrewards.commons so that
 * GlobalExceptionHandler and CorrelationIdFilter (both plain
 * {@code @Component}/{@code @RestControllerAdvice} classes in
 * platform-commons, not auto-registered by any starter) are picked up
 * without every service needing its own copy.
 */
@SpringBootApplication(scanBasePackages = {"com.travelrewards.rewards", "com.travelrewards.commons"})
public class RewardsApplication {
    public static void main(String[] args) {
        SpringApplication.run(RewardsApplication.class, args);
    }
}
