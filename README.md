# Tomato Live

**A real-time, single-city food-delivery backend focused on reliable order processing, concurrency-safe rider dispatch and live tracking.**

Tomato Live is a Java 21 / Spring Boot 4.2.1 modular monolith. Its target is 50,000 orders/day in one city. This is a design target, **not a demonstrated production capacity claim**.

## Current status

As of 2026-12-23:
- Stages 1–4: foundation, authentication, orders, payments, dispatch, offer lifecycle, delivery and tracking — complete.
- Stage 5A: AI-assisted customer support — complete.
- Stage 5B: evaluator actor API and full evaluator workflow — complete.
- Stage 5C: load testing and tuning — complete.
- Stage 5D: production readiness, OpenAPI, deployment and final security review — not started.
- Latest reported suite: 122 tests, zero failures/errors on H2 (22 skipped) and PostgreSQL + Redis + RabbitMQ (0 skipped).

## Product flow

1. Customer creates a menu-backed order with an idempotency key.
2. Payment provider sends a signed webhook.
3. Restaurant accepts the paid order and marks it ready.
4. A transactional outbox publishes the ready event to RabbitMQ.
5. Dispatch finds nearby rider candidates through Redis GEO and reserves a rider transactionally in PostgreSQL.
6. Rider accepts, picks up and completes delivery.
7. Customer receives tracking updates over Server-Sent Events (SSE).

## Technology stack

| Area | Technology |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.2.1 |
| Build | Maven Wrapper |
| API | Spring WebMVC |
| Security | Spring Security, OAuth2 Resource Server, JWT HS256 |
| Persistence | Spring Data JPA / Hibernate |
| Database | PostgreSQL 16, Flyway |
| Geospatial lookup | Redis 7 GEO |
| Messaging | RabbitMQ 4 |
| Local infrastructure | Docker Compose |
| Tests | JUnit 5, Spring Boot Test, MockMvc, H2, PostgreSQL |
| Load testing | k6 2.4.0 |
| AI support | OpenAI Responses API |

## Architecture summary

The application is a modular monolith. PostgreSQL is authoritative for business state. Redis GEO is a candidate index, not an authority for rider eligibility. RabbitMQ carries asynchronous dispatch events. The transactional outbox bridges PostgreSQL commits and broker publication.

```text
Clients (Customer / Restaurant / Rider)
                 |
                 v
       Spring Boot modular monolith
       | Auth / Security             |
       | Order / Payment / Menu      |
       | Restaurant / Rider         |
       | Dispatch / Delivery         |
       | Tracking / Support / Eval   |
                 |
        +--------+---------+
        |        |         |
        v        v         v
   PostgreSQL  Redis GEO  RabbitMQ
   source of   candidates dispatch
   truth       only       messages
```

See [ARCHITECTURE.md](ARCHITECTURE.md) for component responsibilities, detailed flows, schema, concurrency rules, messaging, failure handling, tests and known risks.

## Implemented capabilities

### Identity and orders
- Customer registration/login, BCrypt strength 12, stateless JWT.
- Roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- Menu-backed order creation; server retrieves price and calculates totals using `BigDecimal`.
- Historical item name and unit-price snapshots.
- Customer-scoped idempotency key and SHA-256 request hash.
- Same key + same request returns existing order; same key + changed request conflicts.

### Payments
- HMAC-SHA256 webhook signature over timestamp + `.` + raw body.
- Timestamp tolerance, amount validation and provider event ID deduplication.
- Payment success does not automatically accept the restaurant order.

### Rider location and dispatch
- Authenticated, timestamp-validated rider location ingestion.
- PostgreSQL persists location and heartbeat; Redis GEO finds nearby candidates.
- Riders without a fresh heartbeat for 60 seconds are unavailable.
- Transactional outbox and RabbitMQ dispatch.
- Reservation transaction locks order first, then rider; revalidates eligibility and capacity; increments rider load and inserts offer atomically.
- 30-second offer acceptance window.
- Rejection/expiry releases reserved capacity once; retry scheduler attempts reassignment.
- Typed outcomes: `RESERVED`, `ORDER_NOT_FOUND`, `ORDER_NOT_ELIGIBLE`, `ORDER_ALREADY_ASSIGNED`, `PENDING_OFFER_EXISTS`, `RIDER_ALREADY_OFFERED`, `RIDER_NOT_FOUND`, `RIDER_UNAVAILABLE`.

### Delivery and tracking
- Offer acceptance creates assigned delivery.
- Pickup retains rider capacity; completion releases capacity exactly once.
- Customer-authorized SSE tracking.
- ETA is currently straight-line Haversine distance divided by configured average speed; not road-route or traffic-aware.

### AI support and evaluator
- `POST /api/support/ask` uses backend-owned order context and OpenAI Responses API; provider failure has a safe fallback.
- `POST /api/eval/actors` provisions evaluator actors/data and is disabled by default.

## Data model

| Table | Responsibility |
|---|---|
| `users` | Authentication identity, email, password hash, role, enabled state |
| `customers` | Customer profile |
| `restaurants` | Restaurant ownership, location, active state |
| `riders` | Capacity, current load, online state, heartbeat |
| `menu_items` | Menu, price and availability |
| `orders` | Ownership, lifecycle/payment state, total, idempotency, coordinates, assigned rider |
| `order_items` | Historical item/price snapshots |
| `payments` | Payment state |
| `payment_events` | Processed provider event IDs |
| `rider_locations` | Latest persisted location |
| `rider_offers` | Offer state and expiry |
| `deliveries` | Unique delivery per order |
| `order_events` | Order lifecycle audit |
| `outbox_events` | Pending/published events |

Flyway migrations:
- V1 initial schema.
- V2 menu items and idempotency request hash.
- V3 optional menu-item relation on order items.
- V4 delivery/tracking query indexes.

Hibernate uses `ddl-auto=validate`; schema changes belong in Flyway.

## API inventory

Known implemented route surface (verify controller mappings before treating this as a formal API contract; OpenAPI is Stage 5D):

| Method | Endpoint | Purpose |
|---|---|---|
| POST | `/api/auth/register` | Register customer |
| POST | `/api/auth/login` | Login |
| POST | `/api/orders` | Create idempotent order |
| GET | `/api/orders/{id}` | Order detail |
| PATCH | `/api/orders/{id}/status` | Restaurant status transition |
| POST | `/api/orders/{id}/cancel` | Eligible cancellation |
| GET | `/api/orders/{id}/track` | SSE tracking |
| POST | `/api/payments/webhook` | Signed payment webhook |
| POST | `/api/riders/{id}/location` | Location ingestion |
| PATCH | `/api/riders/{id}/availability` | Availability |
| GET | `/api/riders/nearby` | Nearby riders |
| GET | `/api/riders/{id}/offers` | Rider offers |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | Accept offer |
| POST | `/api/riders/{id}/offers/{offerId}/reject` | Reject offer |
| GET | `/api/riders/{id}/deliveries` | Rider deliveries |
| POST | `/api/riders/{id}/deliveries/{deliveryId}/pickup` | Pickup |
| POST | `/api/riders/{id}/deliveries/{deliveryId}/complete` | Complete |
| POST | `/api/support/ask` | AI support |
| POST | `/api/eval/actors` | Feature-gated evaluator provisioning |

## Messaging topology

| Setting | Value |
|---|---|
| Exchange | `tomato.dispatch` |
| Routing key | `order.ready` |
| Queue | `tomato.dispatch.ready` |
| DLX | `tomato.dispatch.dlx` |
| Dead-letter queue | `tomato.dispatch.dead` |
| Redis GEO key | `riders:geo` |

Tested dispatch configuration:

```properties
outbox.publisher.batch-size=100
outbox.publisher.fixed-delay-ms=200
dispatch.listener.concurrency=4
dispatch.retry.fixed-delay-ms=5000
dispatch.retry.batch-size=50
dispatch.expiry.fixed-delay-ms=1000
spring.task.scheduling.pool.size=4
```

## Testing and measured results

Latest reported tests:

| Profile | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| H2 | 122 | 0 | 0 | 22 |
| PostgreSQL + Redis + RabbitMQ | 122 | 0 | 0 | 0 |

### Controlled 200-order test, post typed-outcome change
- 200/200 assigned; 100 riders with capacity 2.
- HTTP failures: 0.
- Rabbit ready/dead queues after drain: 0/0.
- All four SQL invariants: 0.
- Listener `dispatchDurationMs`: p50 59 ms, p95 118 ms, p99 143.1 ms, max 160 ms.
- k6 dispatch latency: median 1,067.5 ms, p95 3,268.4 ms.
- Workload duration: 7.6 seconds.

Compared with the pre-Step-4 baseline, listener max fell from 645 ms to 160 ms and p99 from 215 ms to 143.1 ms. Median/p95 were broadly flat. This is a targeted race-tail improvement, not a major throughput gain.

### 500-order overload/recovery test
- 500 orders became READY; 100 riders × capacity 2 gave 200 simultaneous slots.
- 300 orders waited while saturated.
- Rider completions released capacity; retry scheduler recovered all waiting orders in six batches.
- 500/500 ultimately delivered; all riders returned to load 0.
- No capacity violations, duplicate deliveries, multiple accepted offers or expired pending offers.
- Rabbit queues drained and outbox publication completed.
- Waiting 300 orders were assigned in about 32.97 seconds after capacity became available.

These controlled tests do not certify 50,000 orders/day.

### Four SQL invariants

```sql
-- 1. Rider load is within capacity.
SELECT COUNT(*) FROM riders
WHERE current_load < 0 OR current_load > capacity;

-- 2. At most one delivery per order.
SELECT COUNT(*) FROM (
  SELECT order_id FROM deliveries GROUP BY order_id HAVING COUNT(*) > 1
) q;

-- 3. At most one accepted offer per order.
SELECT COUNT(*) FROM (
  SELECT order_id FROM rider_offers
  WHERE status = 'ACCEPTED'
  GROUP BY order_id HAVING COUNT(*) > 1
) q;

-- 4. No expired pending offer remains.
SELECT COUNT(*) FROM rider_offers
WHERE status = 'PENDING' AND expires_at <= NOW();
```

All four returned zero on `tomato_live` after the latest benchmark. `tomato_live_test` showed 14 aged pending fixtures because `OfferExpiryScheduler` is disabled in the `postgres-test` profile; do not use that fixture DB result as the live expiry invariant.

## Local development

Prerequisites: Java 21, Docker Engine/Compose, Git. Maven Wrapper is included.

```bash
git clone git@github.com:Sayan-deo/tomato-live.git
cd tomato-live
cp .env.example .env
openssl rand -base64 32
chmod 600 .env
```

Known local services:

| Service | Container | Host port |
|---|---|---|
| PostgreSQL 16 | `tomato-live-postgres` | 5433 → 5432 |
| Redis 7 | `tomato-live-redis` | 6379 |
| RabbitMQ 4 | `tomato-live-rabbitmq` | 5672 / 15672 |

Development DB: `tomato_live`. Integration DB: `tomato_live_test`. Keep separate.

```bash
docker compose up -d
set -a && source .env && set +a
./mvnw spring-boot:run
```

API: `http://localhost:8080`.

Stop app with Ctrl+C, then:

```bash
docker compose down
```

This preserves named volumes. Do not use `docker compose down -v` unless deleting local data intentionally.

### Tests

```bash
./mvnw clean test

JWT_SECRET_BASE64='<test-secret>' \
  ./mvnw -Dspring.profiles.active=postgres-test test
```

## Known limitations and Stage 5D

1. **Payment event concurrency:** same provider event ID submitted concurrently against different orders can race on `payment_events` primary key; loser may return 500.
2. **Outbox transaction duration:** publisher holds DB transaction/locks while waiting for Rabbit confirms; claim/lease redesign may reduce lock duration.
3. **AI controls:** production rate limiting, quotas, timeout/circuit-breaker and budget controls remain.
4. **SSE scaling:** emitter registry is in-memory; multi-instance fan-out/reconnect handling remains.
5. **ETA:** straight-line estimate, not traffic-aware routing.
6. **Operations:** deployment, monitoring, alerting, backups and restore drills remain.
7. **API docs:** OpenAPI and `/docs` remain.
8. **Capacity:** controlled 200/500-order tests are not production capacity certification.

Stage 5D order:
- Security audit: JWT, secrets, webhook replay/concurrency, ownership, evaluator isolation.
- Reliability: payment event race, outbox claim/lease, idempotent consumers.
- Operations: health checks, metrics, logs, dashboards, alerts, backups/restore.
- API contract: OpenAPI and route/schema verification.
- Deployment: production image, environment separation, TLS, rollout/rollback.
- Final verification: production-profile tests, smoke tests and measured capacity tests.

Do not jump to EKS before application-level security and reliability gaps are closed.

## Project structure

```text
src/main/java/com/tomato/live/
  auth/ customer/ delivery/ dispatch/ menu/ order/
  payment/ restaurant/ rider/ security/ support/
  tracking/ user/ eval/
  TomatoLiveApplication.java

src/main/resources/
  application.properties
  db/migration/V1__initial_schema.sql
  db/migration/V2__add_menu_and_idempotency.sql
  db/migration/V3__link_order_items_to_menu.sql
  db/migration/V4__delivery_tracking_indexes.sql
```

This is a representative package view, not a promise that every folder/class is shown. See `ARCHITECTURE.md` for detailed interactions.

## License

No license has been selected. Until one is added, do not assume reuse, modification or redistribution is permitted.
