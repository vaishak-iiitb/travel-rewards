package com.travelrewards.rewards.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * One page of a keyset-paginated list. {@code next_cursor} is always present: null on the last
 * page (written out explicitly even though the API omits nulls elsewhere, so "no more pages" is
 * never confused with "field missing").
 */
public record Page<T>(List<T> items, @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) {}
