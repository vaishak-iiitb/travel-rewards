# STATE.md (after S1)

## Modules
- platform-commons   (empty jar; S2, S3 fill it)  package com.travelrewards.commons
- events-contract    (empty jar; S8 fills it)      package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db   package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db   package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db   package com.travelrewards.payment
- spend-simulator    plain Java CLI placeholder         package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JDBC (no JPA), Flyway, Postgres 16. Testcontainers only (never H2).

## Public classes
None yet besides *Application main classes and *SmokeTest.

## DB
Flyway enabled, no migrations yet (src/main/resources/db/migration/.gitkeep). Next: rewards V001__init.sql in S4.

## Infra (docker-compose)
- postgres:16 host port 5433 (user/pass postgres/postgres), DBs: rewards_db, booking_db, payment_db
- redis 6379
- kafka (KRaft, apache/kafka:3.9.0) host localhost:9092, in-network kafka:19092
- kafka-ui http://localhost:8090

## Kafka topics
None yet (S8).

## Make targets
up, down, reset, logs, ps, build, test, verify, verify-env

## Env vars (defaults in application.yml)
DB_URL, DB_USER, DB_PASSWORD

## Tests
3 services x 2 smoke tests = 6, all require Docker running.

## Known issues / TODO
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
