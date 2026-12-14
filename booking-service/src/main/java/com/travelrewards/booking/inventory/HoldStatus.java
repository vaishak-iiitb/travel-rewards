package com.travelrewards.booking.inventory;

/** ACTIVE -> CONFIRMED | RELEASED | EXPIRED. Only ACTIVE holds seats that can still come back. */
public enum HoldStatus { ACTIVE, CONFIRMED, RELEASED, EXPIRED, /** a confirmed booking was cancelled (S27): seats back on sale */ CANCELLED }
