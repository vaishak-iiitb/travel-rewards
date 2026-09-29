-- One Postgres instance, three logically separate databases (ADR-04: DB per service).
CREATE DATABASE rewards_db;
CREATE DATABASE booking_db;
CREATE DATABASE payment_db;
