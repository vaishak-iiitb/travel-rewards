-- S15: booking schema from blueprint 5.6 (cross-cutting tables are in V001).
-- Holds, bookings, tickets and saga tables are created now and used from S16 on.

CREATE TABLE flight_schedules (
  id UUID PRIMARY KEY,
  flight_no TEXT NOT NULL UNIQUE,
  origin CHAR(3) NOT NULL, destination CHAR(3) NOT NULL,
  dep_time TIME NOT NULL,                        -- local time at origin (all seeded airports: IST)
  duration_min INT NOT NULL CHECK (duration_min > 0),
  days_of_week INT NOT NULL CHECK (days_of_week BETWEEN 1 AND 127),   -- bit 0 = Monday ... bit 6 = Sunday
  CHECK (origin <> destination)
);

CREATE TABLE flight_instances (
  id UUID PRIMARY KEY,
  schedule_id UUID NOT NULL REFERENCES flight_schedules(id),
  flight_no TEXT NOT NULL,
  origin CHAR(3) NOT NULL, destination CHAR(3) NOT NULL,
  departure_at TIMESTAMPTZ NOT NULL, arrival_at TIMESTAMPTZ NOT NULL,
  status TEXT NOT NULL DEFAULT 'SCHEDULED',
  UNIQUE (schedule_id, departure_at),
  CHECK (arrival_at > departure_at)
);
-- Search: equality on origin, destination, then a range on departure_at. Equality columns first,
-- the range column last, so one index range scan returns exactly the day's flights in order.
CREATE INDEX idx_flights_search ON flight_instances(origin, destination, departure_at);

CREATE TABLE fare_buckets (
  id UUID PRIMARY KEY,
  flight_instance_id UUID NOT NULL REFERENCES flight_instances(id),
  cabin TEXT NOT NULL CHECK (cabin IN ('ECONOMY','PREMIUM_ECONOMY','BUSINESS')),
  fare_class CHAR(1) NOT NULL,
  price_paise BIGINT NOT NULL CHECK (price_paise > 0),
  seats_total INT NOT NULL CHECK (seats_total >= 0),
  seats_available INT NOT NULL CHECK (seats_available >= 0 AND seats_available <= seats_total),
  version INT NOT NULL DEFAULT 0,
  UNIQUE (flight_instance_id, cabin, fare_class)  -- also serves the search join by flight_instance_id
);

CREATE TABLE bookings (
  id UUID PRIMARY KEY,
  pnr CHAR(6) UNIQUE,                             -- assigned at ticketing
  user_id UUID NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('PENDING','CONFIRMED','FAILED','CANCELLED')),
  fare_bucket_id UUID NOT NULL REFERENCES fare_buckets(id),
  passenger_count INT NOT NULL CHECK (passenger_count BETWEEN 1 AND 9),
  total_paise BIGINT NOT NULL,
  coins_used BIGINT NOT NULL DEFAULT 0 CHECK (coins_used >= 0),
  cash_paise BIGINT NOT NULL CHECK (cash_paise >= 0),
  failure_reason TEXT,
  idempotency_key TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (user_id, idempotency_key),
  CHECK (total_paise = cash_paise + coins_used * 100)   -- 1 coin = Rs 1 = 100 paise
);
CREATE INDEX idx_bookings_user ON bookings(user_id, created_at DESC, id DESC);

CREATE TABLE holds (
  id UUID PRIMARY KEY,
  fare_bucket_id UUID NOT NULL REFERENCES fare_buckets(id),
  booking_id UUID NOT NULL REFERENCES bookings(id) UNIQUE,   -- one hold per booking
  quantity INT NOT NULL CHECK (quantity > 0),
  status TEXT NOT NULL CHECK (status IN ('ACTIVE','CONFIRMED','RELEASED','EXPIRED')),
  expires_at TIMESTAMPTZ NOT NULL,
  hard_expires_at TIMESTAMPTZ NOT NULL,
  CHECK (expires_at <= hard_expires_at)
);
CREATE INDEX idx_holds_expiry ON holds(expires_at) WHERE status = 'ACTIVE';
CREATE INDEX idx_holds_bucket ON holds(fare_bucket_id) WHERE status IN ('ACTIVE','CONFIRMED');

CREATE TABLE passengers (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  first_name TEXT NOT NULL, last_name TEXT NOT NULL,
  dob DATE NOT NULL, gender TEXT NOT NULL
);
CREATE INDEX idx_passengers_booking ON passengers(booking_id);

CREATE TABLE tickets (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  passenger_id UUID NOT NULL REFERENCES passengers(id),
  ticket_no TEXT NOT NULL UNIQUE,
  issued_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (booking_id, passenger_id)               -- ticketing idempotency
);

CREATE TABLE saga_instances (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL UNIQUE REFERENCES bookings(id),
  state TEXT NOT NULL,
  attempt INT NOT NULL DEFAULT 0,
  next_retry_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  version BIGINT NOT NULL DEFAULT 0,
  context JSONB NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_saga_due ON saga_instances(next_retry_at)
  WHERE state NOT IN ('CONFIRMED','COMPENSATED','FAILED');

CREATE TABLE saga_step_log (
  id BIGSERIAL PRIMARY KEY,
  saga_id UUID NOT NULL REFERENCES saga_instances(id),
  step TEXT NOT NULL,
  direction TEXT NOT NULL CHECK (direction IN ('FORWARD','COMPENSATE')),
  outcome TEXT NOT NULL,
  detail TEXT,
  at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_saga_steps ON saga_step_log(saga_id, id);

CREATE TABLE payment_attempts (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  operation TEXT NOT NULL CHECK (operation IN ('AUTHORIZE','CAPTURE','VOID','REFUND')),
  idempotency_key TEXT NOT NULL UNIQUE,
  payment_ref TEXT,
  status TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
