package com.travelrewards.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Simulated card gateway (S14). scanBasePackages includes com.travelrewards.commons for the
 * shared GlobalExceptionHandler (problem+json), CorrelationIdFilter and the Clock bean.
 */
@SpringBootApplication(scanBasePackages = {"com.travelrewards.payment", "com.travelrewards.commons"})
public class PaymentApplication {
    public static void main(String[] args) {
        SpringApplication.run(PaymentApplication.class, args);
    }
}
