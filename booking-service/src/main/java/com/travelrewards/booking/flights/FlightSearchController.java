package com.travelrewards.booking.flights;

import com.travelrewards.booking.flights.FlightSearchService.Query;
import com.travelrewards.booking.flights.FlightSearchService.Results;
import com.travelrewards.booking.flights.FlightSearchService.Sort;
import com.travelrewards.commons.error.ValidationException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public flight search (FR-B1). Simulated schedules; seat counts may be up to one cache TTL old. */
@RestController
public class FlightSearchController {

    static final Set<String> CABINS = Set.of("ECONOMY", "PREMIUM_ECONOMY", "BUSINESS");
    static final int MAX_DAYS_AHEAD = 365;

    private final FlightSearchService search;

    public FlightSearchController(FlightSearchService search) {
        this.search = search;
    }

    @GetMapping("/api/flights/search")
    public Results search(
            @RequestParam("origin") @Pattern(regexp = "[A-Z]{3}") String origin,
            @RequestParam("destination") @Pattern(regexp = "[A-Z]{3}") String destination,
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(name = "cabin", defaultValue = "ECONOMY") String cabin,
            @RequestParam(name = "passengers", defaultValue = "1") @Min(1) @Max(9) int passengers,
            @RequestParam(name = "sort", defaultValue = "price") String sort,
            @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(100) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(50) int size) {
        if (origin.equals(destination)) {
            throw new ValidationException("SAME_ORIGIN_AND_DESTINATION", "origin and destination must differ");
        }
        String cabinUpper = cabin.toUpperCase(Locale.ROOT);
        if (!CABINS.contains(cabinUpper)) {
            throw new ValidationException("INVALID_CABIN", "cabin must be one of " + CABINS);
        }
        Sort sortBy;
        try {
            sortBy = Sort.valueOf(sort.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ValidationException("INVALID_SORT", "sort must be price, departure or duration");
        }
        LocalDate today = search.today();
        if (date.isBefore(today) || date.isAfter(today.plusDays(MAX_DAYS_AHEAD))) {
            throw new ValidationException("DATE_OUT_OF_RANGE", "date must be between today and " + MAX_DAYS_AHEAD + " days ahead");
        }
        return search.search(new Query(origin, destination, date, cabinUpper, passengers, sortBy, page, size));
    }
}
