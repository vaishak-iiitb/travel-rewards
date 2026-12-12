package com.travelrewards.booking;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Flight search, inventory holds and the booking saga. scanBasePackages includes
 * com.travelrewards.commons for the shared problem+json handler, correlation ids and the Clock bean.
 */
@SpringBootApplication(scanBasePackages = {"com.travelrewards.booking", "com.travelrewards.commons"})
public class BookingApplication {
    public static void main(String[] args) {
        SpringApplication.run(BookingApplication.class, args);
    }
}
