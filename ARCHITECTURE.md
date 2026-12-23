# Tomato Live — Detailed System Architecture

**Snapshot:** 2026-12-23  
**Implementation status:** Stages 1–4, 5A, 5B and 5C complete; Stage 5D pending.  
**Important:** 50,000 orders/day is a design target, not a measured production capacity claim.

## 1. Purpose and system boundary

Tomato Live is a single-city food-delivery backend implemented as a Java 21 / Spring Boot 4.2.1 modular monolith. It supports customer order creation, signed payment confirmation, restaurant order progression, rider location ingestion, asynchronous rider dispatch, offer acceptance/rejection/expiry, delivery pickup/completion, customer SSE tracking and AI-assisted customer support.

The primary engineering requirement is correctness during concurrent dispatch:

- One order must not receive multiple active assignments.
- A rider's reserved load must never exceed configured capacity.
- Capacity must be released exactly once.
- A committed READY order must not lose its dispatch event between PostgreSQL and RabbitMQ.
- Duplicate HTTP requests and duplicate broker deliveries must not create duplicate business effects.

The application is intentionally one deployable process. Domain packages provide modular boundaries without adding network hops between internal domains.

## 2. Architecture principles and source-of-truth boundaries

### 2.1 Modular monolith

The application is a single Spring Boot deployment with domain-oriented packages. This is a deliberate trade-off: the current workflows benefit from local method calls and database transactions. Splitting into microservices before independent scaling or ownership needs are demonstrated would add network failure modes, distributed tracing, deployment complexity and eventual-consistency problems.

### 2.2 Authority by component

| Component | Authoritative for | Not authoritative for |
|---|---|---|
| PostgreSQL | Orders, payments, rider capacity, offers, deliveries, audit and outbox records | Fast proximity ranking |
| Redis GEO | Candidate coordinates and proximity ordering | Rider eligibility, capacity, assignment |
| RabbitMQ | Asynchronous event transport | Durable business state |
| Spring domain services | Business decisions and transaction orchestration | Payment-provider settlement truth |
| OpenAI Responses API | Generated support wording | Order, payment, rider or ETA facts |

Redis may return a stale rider candidate. PostgreSQL must revalidate online status, heartbeat freshness and capacity before reservation. RabbitMQ may redeliver a message; the consumer and reservation transaction must tolerate duplicate processing.

### 2.3 Transactional boundary

The business state change that makes an order READY and its outbox event are persisted in the same PostgreSQL transaction. A separate publisher later sends the event to RabbitMQ. This avoids the classic dual-write gap where the order commits but message publication fails.

The current publisher holds a database transaction/row locks while waiting for RabbitMQ publisher confirms. This is implemented and tested, but its lock duration is a known hardening concern.

## 3. Component topology

```text
 Customer        Restaurant         Rider
    |                 |               |
    +-----------------+---------------+
                      | HTTP + JWT
                      v
+----------------------------------------------------------+
|               Spring Boot modular monolith               |
|                                                          |
| Auth/Security  Customer  Restaurant  Menu  Order         |
| Payment        Rider     Dispatch    Delivery            |
| Tracking/SSE   AI Support             Evaluator           |
|                                                          |
| Schedulers: outbox publisher, dispatch retry, offer expiry|
+-------------------+----------------+---------------------+
                    |                |
                    v                v
               PostgreSQL          Redis GEO
                    ^
                    | outbox publisher
                    v
                 RabbitMQ
                    |
                    +---- order-ready listener ----> Dispatch

AI support service ----> OpenAI Responses API
```

### 3.1 Module responsibilities

| Module | Responsibility |
|---|---|
| `auth` | Customer registration/login and JWT issuance. |
| `security` | JWT validation, roles, endpoint/method authorization. |
| `user` | Shared user identity and role data. |
| `customer` | Customer profile and ownership relationship. |
| `restaurant` | Restaurant ownership, active state and order progression. |
| `menu` | Menu item ownership, price and availability. |
| `order` | Order creation, idempotency, lifecycle and order event history. |
| `payment` | Webhook signature validation and payment state transitions. |
| `rider` | Rider profile, availability, heartbeat and location. |
| `dispatch` | Candidate selection, reservation, offer lifecycle, outbox, listener and retry. |
| `delivery` | Delivery assignment, pickup, completion and capacity release. |
| `tracking` | Customer-authorized SSE stream and ETA estimate. |
| `support` | Backend-owned order context and AI response generation. |
| `eval` | Test actor provisioning behind a feature flag. |

## 4. Technology and local infrastructure

| Layer | Implementation |
|---|---|
| Runtime | Java 21 |
| Framework | Spring Boot 4.2.1 |
| Build | Maven Wrapper |
| HTTP | Spring WebMVC |
| Security | Spring Security, OAuth2 Resource Server, JWT HS256 |
| Persistence | Spring Data JPA / Hibernate |
| Database | PostgreSQL 16 |
| Schema | Flyway V1–V4 |
| Geo candidate index | Redis 7 GEO |
| Messaging | RabbitMQ 4 |
| Local runtime | Docker Compose |
| Default test database | H2 |
| Integration test dependencies | PostgreSQL + Redis + RabbitMQ |
| Load testing | k6 2.4.0 |
| AI provider | OpenAI Responses API |

Known local endpoints:

| Service | Container | Host binding |
|---|---|---|
| PostgreSQL | `tomato-live-postgres` | `localhost:5433` → container `5432` |
| Redis | `tomato-live-redis` | `localhost:6379` |
| RabbitMQ AMQP | `tomato-live-rabbitmq` | `localhost:5672` |
| RabbitMQ management | `tomato-live-rabbitmq` | `localhost:15672` |
| Spring Boot | local process | `localhost:8080` |

Development database is `tomato_live`; PostgreSQL integration database is `tomato_live_test`. They must remain separate. PostgreSQL and RabbitMQ use named Docker volumes; `docker compose down` preserves them, while `docker compose down -v` deletes them.

## 5. Authentication and authorization

### 5.1 Current token model

- JWT algorithm: HS256.
- Issuer: `tomato-live`.
- Roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- Password hashing: BCrypt strength 12.
- Stateless Spring Security configuration.
- Access-token lifetime: 15 minutes, per current implementation notes.
- Signing secret supplied through environment configuration.

The token subject identifies the user; role claims map to Spring Security authorities.

### 5.2 Ownership rules

- Customer order operations must be scoped to the authenticated customer.
- Restaurant order transitions must be scoped to the restaurant owned by the principal.
- Rider location, offers and deliveries must be scoped to the authenticated rider.
- Support context query includes an order/customer ownership predicate.
- SSE tracking is authorized for the order-owning customer.
- Evaluator actor provisioning is disabled by default and only suitable for isolated test environments.

### 5.3 Not implemented / review required

Refresh-token rotation, token revocation, logout invalidation, production signing-key rotation, complete per-route authorization audit and formal rate limits remain outside the completed stages.

## 6. Order creation and idempotency

### 6.1 API request

`POST /api/orders` requires an authenticated customer and `Idempotency-Key`. The request contains restaurant ID, delivery coordinates, menu item IDs and quantities. The client does not supply authoritative prices.

### 6.2 Processing

```text
Client
  | POST /api/orders + JWT + Idempotency-Key
  v
OrderController
  | validate request and principal
  v
OrderService
  | resolve customer
  | calculate canonical SHA-256 request hash
  | lookup customer + idempotency key
  +-- found, same hash ------> return existing order
  +-- found, different hash -> 409 Conflict
  +-- not found
         |
         v
  OrderCreationWriter (separate transaction)
         | validate active restaurant
         | load menu items from PostgreSQL
         | validate restaurant ownership and availability
         | calculate totals from persisted prices
         | persist order and item snapshots
         v
      PostgreSQL
```

### 6.3 Rules and expected outcomes

- Idempotency key is scoped to customer.
- Same customer + same key + same logical request returns the existing order.
- Same customer + same key + changed request returns conflict.
- A database unique constraint is the final concurrency guard.
- Writer transaction is separated so a uniqueness violation rolls back before the caller reloads the winning row.

| Scenario | Expected response |
|---|---|
| New order | `201 Created` |
| Same key and payload retry | `200 OK` |
| Same key, changed payload | `409 Conflict` |
| Missing/invalid token | `401 Unauthorized` |
| Wrong role | `403 Forbidden` |

Menu prices are retrieved from PostgreSQL and calculations use `BigDecimal`. Order items retain item-name and unit-price snapshots to preserve historical values after menu changes.

## 7. Order lifecycle and payment

### 7.1 Order states

```text
PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED
   |
   +----> CANCELLED (only when cancellation rules permit)
```

Restaurant transitions are ownership-checked and payment-gated. Customer cancellation is restricted to eligible unpaid orders. State changes are written to `order_events`.

Payment state is separate from order state. Payment success does not automatically mean the restaurant accepted the order.

### 7.2 Payment webhook

`POST /api/payments/webhook` performs the following checks:

1. Reads the raw request body.
2. Parses and validates the timestamp.
3. Enforces timestamp tolerance.
4. Computes HMAC-SHA256 over `timestamp + "." + raw body`.
5. Compares the supplied signature.
6. Parses the provider event.
7. Validates payment amount against the persisted order total.
8. Records provider event ID for duplicate handling.
9. Updates payment state transactionally.

### 7.3 Known payment race

The same provider event ID concurrently submitted against different orders can race on the `payment_events` primary key. The losing request may currently return HTTP 500. Stage 5D must define the event/order binding semantics, catch uniqueness conflicts deterministically and add concurrent tests for same-event/same-order and same-event/different-order cases.

## 8. Rider location and availability

Riders submit authenticated location updates to `POST /api/riders/{id}/location`.

The service:
- Verifies rider ownership.
- Validates coordinates and timestamps.
- Rejects stale or equal timestamps.
- Persists the latest location in PostgreSQL.
- Synchronizes Redis GEO after database commit.

A rider with no fresh heartbeat for 60 seconds is treated as unavailable. Redis may retain stale coordinates; PostgreSQL heartbeat and availability state decide eligibility.

Redis GEO key:

```text
riders:geo
```

Redis is only a candidate index. A rider returned by GEO is not guaranteed to be online, fresh or under capacity.

## 9. Dispatch pipeline

### 9.1 End-to-end sequence

```text
Restaurant marks order READY
          |
          v
PostgreSQL transaction
  - update order state
  - insert order event
  - insert outbox event
          |
        COMMIT
          v
OutboxPublisher scheduler
  - select unpublished rows
  - FOR UPDATE SKIP LOCKED
  - publish to RabbitMQ
  - wait for correlated publisher confirm
  - record published_at / attempts
          |
          v
RabbitMQ exchange: tomato.dispatch
routing key: order.ready
queue: tomato.dispatch.ready
          |
          v
OrderReadyListener (concurrency 4)
          |
          v
DispatchService
  - load/recheck order
  - check pending offer
  - query Redis GEO candidates
  - attempt transactional reservations
          |
          v
RiderOfferReservationService
  - lock order row
  - validate order/payment/assignment/pending offer
  - lock rider row
  - validate online/fresh/capacity
  - increment rider current_load
  - insert PENDING rider offer
  - commit
```

### 9.2 RabbitMQ topology

| Property | Value |
|---|---|
| Exchange | `tomato.dispatch` |
| Routing key | `order.ready` |
| Main queue | `tomato.dispatch.ready` |
| Dead-letter exchange | `tomato.dispatch.dlx` |
| Dead-letter queue | `tomato.dispatch.dead` |
| Listener concurrency | 4 in locked benchmark config |

### 9.3 Outbox publisher

The outbox makes the READY state transition and dispatch intent atomic in PostgreSQL. The publisher later publishes rows and waits for broker confirms.

Known behaviour:
- Batch size 100.
- Polling delay 200 ms.
- Uses `FOR UPDATE SKIP LOCKED`.
- Uses correlated publisher confirms.
- Checks acknowledgement and unroutable status.
- Tracks attempts and `published_at`.
- Adds `x-tomato-publish-started-at` header.
- Logs per-message confirm and per-batch duration.

**Known limitation:** the database transaction/row locks remain held while waiting for RabbitMQ confirms. This can increase lock duration. A claim/lease design is a future option; it must preserve crash recovery, no lost events and duplicate-safe publication.

### 9.4 Dispatch instrumentation

- `brokerDeliveryDelayMs`: publisher start to listener entry; includes broker transit and queue waiting, not pure queue wait.
- `eventAgeMs`: event creation to listener entry.
- `dispatchDurationMs`: listener processing duration.
- Retry scheduler logs candidate count, offers created and batch duration.

### 9.5 Candidate selection

1. Redis GEO returns nearby candidate IDs ordered by distance.
2. PostgreSQL revalidates each candidate.
3. Rider must be online, have a fresh heartbeat and have remaining capacity.
4. A rider already offered the order is excluded.
5. Reservation transaction makes the final decision.

## 10. Reservation concurrency and typed outcomes

### 10.1 Lock order

The reservation service uses a stable lock order:

```text
1. Lock order row.
2. Validate order state, payment, assignment and pending offer.
3. Lock rider row.
4. Validate rider existence, availability, freshness and capacity.
5. Increment rider current_load.
6. Insert pending offer.
7. Commit.
```

**Order first, rider second.** Changing this order casually risks deadlocks. The capacity increment and offer insert must remain in the same transaction.

### 10.2 Typed outcomes

`RiderOfferReservationService.reserve(orderId, riderId)` returns a result containing a typed outcome and an offer reservation when successful.

| Outcome | Meaning | Dispatch action |
|---|---|---|
| `RESERVED` | Reservation and pending offer created. | Stop; success. |
| `ORDER_NOT_FOUND` | Order missing. | Stop. |
| `ORDER_NOT_ELIGIBLE` | State/payment disallows dispatch. | Stop. |
| `ORDER_ALREADY_ASSIGNED` | Another worker assigned order. | Stop. |
| `PENDING_OFFER_EXISTS` | Another active offer exists. | Stop. |
| `RIDER_ALREADY_OFFERED` | Same rider already offered this order. | Try next candidate. |
| `RIDER_NOT_FOUND` | Candidate no longer exists. | Try next candidate. |
| `RIDER_UNAVAILABLE` | Offline, stale, full or otherwise ineligible. | Try next candidate. |

Previously, an empty `Optional` represented several different reasons. That caused a listener to keep scanning candidates even after another worker had created a pending offer. Typed outcomes let the listener stop on order-level outcomes and only advance for rider-level rejections.

### 10.3 Retry scheduler

Known settings:

```properties
dispatch.retry.enabled=true
dispatch.retry.fixed-delay-ms=5000
dispatch.retry.batch-size=50
```

The scheduler selects eligible READY + paid + unassigned orders without pending offers and retries dispatch. It is the recovery path when no rider is currently available or a previous offer was rejected/expired.

### 10.4 Offer expiry

Known settings:

```properties
dispatch.expiry.enabled=true
dispatch.expiry.fixed-delay-ms=1000
```

Offers have a 30-second acceptance window. Expiry marks pending offers terminal and releases reserved capacity once. The order can then be retried.

The `postgres-test` profile disables expiry for deterministic integration tests. Aged pending fixtures can remain in `tomato_live_test` after the test process exits. This is distinct from the workload DB invariant.

## 11. Offer and delivery lifecycle

Offer states include `PENDING`, `ACCEPTED`, `REJECTED`, `EXPIRED`, `CANCELLED`.

```text
PENDING -> ACCEPTED
        -> REJECTED
        -> EXPIRED
        -> CANCELLED
```

A slot is reserved when the pending offer is created, not when it is accepted. This prevents concurrent orders from claiming the same final rider slot while offers are awaiting response.

| Event | Rider capacity |
|---|---|
| Offer created | Increment once |
| Offer accepted | Keep reservation |
| Offer rejected | Release once |
| Offer expires | Release once |
| Offer cancelled | Release once according to cancellation path |
| Delivery picked up | Keep reservation |
| Delivery completed | Decrement once |
| Duplicate terminal request | No second decrement |

An accepted offer creates a delivery record. Delivery is unique per order. Pickup changes order/delivery state to `PICKED_UP`. Completion changes both to `DELIVERED` and releases rider load exactly once.

## 12. Customer tracking and ETA

Endpoint: `GET /api/orders/{id}/track`.

The SSE stream is authorized for the customer who owns the order. Updates may contain order status, assigned rider, rider coordinates, destination coordinates, distance estimate, ETA estimate and location timestamp.

Current ETA:

```text
distance = Haversine(rider coordinate, destination coordinate)
ETA = straight-line distance / configured average speed
```

It is not road-route or traffic-aware.

The emitter registry is in application memory and is suitable for one application instance. Multi-instance deployment needs shared event fan-out (for example Redis Pub/Sub), reconnect/last-event semantics, heartbeat handling and stale emitter cleanup.

## 13. AI-assisted support

Endpoint: `POST /api/support/ask`.

```text
Authenticated customer
       |
       v
Support controller
       | validate identity/request
       v
Order support context query
       | ownership predicate: order belongs to customer
       | read current order/payment/delivery/rider facts
       v
Support response generator
       | build grounded context
       v
OpenAI Responses API
       |
       v
Answer or safe fallback
```

The AI model is not operational truth. PostgreSQL/domain services provide facts. The model must not invent order status, payment status, rider location or ETA. ETA is supplied only for a relevant delivery state and fresh rider location. Provider errors use a fallback.

The implementation avoids intentionally logging customer questions, secrets and raw provider response bodies. Production rate limits, quotas, timeouts, circuit breaker, token budgets and abuse controls remain Stage 5D work.

## 14. Evaluator API

`POST /api/eval/actors` provisions evaluator users/roles, tokens, rider coordinates and menu fixtures.

Feature flag:

```properties
EVAL_API_ENABLED=false
```

It defaults off. It must remain disabled in production and only be enabled in isolated evaluator/test environments.

The tested workflow covers actor provisioning, order creation, signed payment webhook, restaurant acceptance/ready, outbox/Rabbit dispatch, offer acceptance, delivery retrieval, pickup, location/tracking/support and completion. Rider capacity returns to zero.

## 15. Relational data model

| Table | Responsibility |
|---|---|
| `users` | Login identity, email, password hash, role and enabled state |
| `customers` | Customer profile |
| `restaurants` | Restaurant profile, owner, location and active state |
| `riders` | Capacity, current load, online state and last-seen time |
| `menu_items` | Menu, prices and availability |
| `orders` | Customer/restaurant, status/payment, total, idempotency, coordinates, assigned rider |
| `order_items` | Item quantity and historical name/price snapshots |
| `payments` | Payment record and order relationship |
| `payment_events` | Processed provider event IDs |
| `rider_locations` | Latest rider coordinate |
| `rider_offers` | Offer state, order/rider and expiry |
| `deliveries` | Unique delivery per order |
| `order_events` | Order state history |
| `outbox_events` | Event payload, created/published timestamps and attempts |

Flyway migrations:
- V1: initial schema.
- V2: menu items, request hash and idempotency lookup.
- V3: optional order-item menu reference while preserving snapshots.
- V4: delivery, tracking and rider lookup indexes.

Known constraints include UUID primary keys, foreign keys, unique email, customer-scoped idempotency key, unique `(order_id, rider_id)` offer pair, unique delivery per order and rider load check `0 <= current_load <= capacity`. Hibernate uses `ddl-auto=validate`.

## 16. Four SQL invariants

Run after controlled workload tests:

```sql
-- 1. No rider capacity violations.
SELECT COUNT(*) AS capacity_violations
FROM riders
WHERE current_load < 0 OR current_load > capacity;

-- 2. No duplicate deliveries per order.
SELECT COUNT(*) AS duplicate_deliveries
FROM (
  SELECT order_id FROM deliveries
  GROUP BY order_id HAVING COUNT(*) > 1
) q;

-- 3. No more than one accepted offer per order.
SELECT COUNT(*) AS multiple_accepted_offers
FROM (
  SELECT order_id FROM rider_offers
  WHERE status = 'ACCEPTED'
  GROUP BY order_id HAVING COUNT(*) > 1
) q;

-- 4. No expired pending offers.
SELECT COUNT(*) AS expired_pending_offers
FROM rider_offers
WHERE status = 'PENDING' AND expires_at <= NOW();
```

All four returned zero on `tomato_live` after the latest controlled benchmark. `tomato_live_test` had 14 aged pending fixture offers because expiry is disabled in the `postgres-test` profile. Do not mix the test-fixture result with the live workload DB invariant.

## 17. API inventory

Known implemented route surface; formal request/response schemas and status codes must be checked against controller code when OpenAPI is added.

| Method | Route | Domain |
|---|---|---|
| POST | `/api/auth/register` | Auth |
| POST | `/api/auth/login` | Auth |
| POST | `/api/orders` | Order |
| GET | `/api/orders/{id}` | Order |
| PATCH | `/api/orders/{id}/status` | Order/Restaurant |
| POST | `/api/orders/{id}/cancel` | Order |
| GET | `/api/orders/{id}/track` | Tracking/SSE |
| POST | `/api/payments/webhook` | Payment |
| POST | `/api/riders/{id}/location` | Rider |
| PATCH | `/api/riders/{id}/availability` | Rider |
| GET | `/api/riders/nearby` | Rider/Dispatch |
| GET | `/api/riders/{id}/offers` | Dispatch |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | Dispatch |
| POST | `/api/riders/{id}/offers/{offerId}/reject` | Dispatch |
| GET | `/api/riders/{id}/deliveries` | Delivery |
| POST | `/api/riders/{id}/deliveries/{deliveryId}/pickup` | Delivery |
| POST | `/api/riders/{id}/deliveries/{deliveryId}/complete` | Delivery |
| POST | `/api/support/ask` | Support |
| POST | `/api/eval/actors` | Evaluator |

## 18. Configuration and schedulers

Locked benchmark settings:

```properties
outbox.publisher.batch-size=100
outbox.publisher.fixed-delay-ms=200
dispatch.listener.concurrency=4
dispatch.listener.auto-startup=true
dispatch.retry.enabled=true
dispatch.retry.fixed-delay-ms=5000
dispatch.retry.batch-size=50
dispatch.expiry.enabled=true
dispatch.expiry.fixed-delay-ms=1000
spring.task.scheduling.pool.size=4
```

Known environment-backed settings:

| Variable | Purpose |
|---|---|
| `DB_URL` | PostgreSQL JDBC URL |
| `DB_USERNAME` | PostgreSQL user |
| `DB_PASSWORD` | PostgreSQL password |
| `JWT_SECRET_BASE64` | JWT signing secret |
| `OPENAI_API_KEY` | OpenAI credential |
| `EVAL_API_ENABLED` | Evaluator feature flag |
| `OUTBOX_PUBLISHER_ENABLED` | Outbox publisher toggle |
| `DISPATCH_LISTENER_CONCURRENCY` | Rabbit listener concurrency |
| `DISPATCH_LISTENER_AUTO_STARTUP` | Listener startup toggle |
| `DISPATCH_RETRY_ENABLED` | Retry scheduler toggle |
| `DISPATCH_EXPIRY_ENABLED` | Offer expiry toggle |
| `SCHEDULER_POOL_SIZE` | Spring scheduler pool size |

Exact values/defaults must be verified in the checked-out properties files before production deployment. `.env` is local-only and gitignored; `.env.example` must contain placeholders only.

## 19. Observability and load-test interpretation

Current instrumentation includes outbox batch and per-message confirm durations, publish-start header, broker delivery delay, event age, dispatch duration and retry batch timing.

Metric definitions matter:
- `brokerDeliveryDelayMs` includes broker transit and queue waiting; it is not pure queue wait.
- `eventAgeMs` is event creation to listener entry.
- `dispatchDurationMs` is listener dispatch execution.
- DB READY→Offer is order-ready time to first offer.
- DB Publish→Offer is publication time to offer.
- k6 dispatch latency includes the load script's polling/observation behaviour and is not equal to listener execution time.

### 19.1 Controlled 200-order benchmark after typed outcomes

Configuration: outbox batch 100, poll delay 200 ms, listener concurrency 4, scheduler pool 4, 100 riders with capacity 2, 200 orders.

| Metric | Post-Step-4 result |
|---|---:|
| Orders assigned | 200/200 |
| Listener p50 | 59 ms |
| Listener p95 | 118 ms |
| Listener p99 | 143.1 ms |
| Listener max | 160 ms |
| k6 dispatch median | 1,067.5 ms |
| k6 dispatch p95 | 3,268.4 ms |
| Workload duration | 7.6 s |
| HTTP failures | 0 |
| Rabbit ready/dead after drain | 0/0 |
| Four SQL invariant counts | 0/0/0/0 |

Pre/post comparison:
- Listener p50: 56.5 → 59.0 ms (flat).
- Listener p95: 113.1 → 118.0 ms (flat).
- Listener p99: 215.0 → 143.1 ms.
- Listener max: 645 → 160 ms.
- k6 dispatch p95: 3,495.0 → 3,268.4 ms.

The improvement is primarily race handling and listener tail latency. It is not a major median/p95 or throughput improvement.

### 19.2 500-order overload and recovery

Scenario: 500 READY orders, 100 riders, capacity 2 each (200 simultaneous slots), 50 VUs, 25-second saturation hold, then rider pickup/completion releases capacity.

Reported:
- 500/500 created, paid and READY.
- READY burst approximately 2.9 seconds.
- 300 orders waited while saturated.
- Retry scheduler recovered 300 orders in six batches of 50.
- All 500 delivered; all 100 riders returned to load 0.
- No capacity violations, duplicate deliveries, multiple accepted offers or expired pending offers.
- Outbox published all 500 and Rabbit queues drained.
- Waiting 300 orders assigned in about 32.97 seconds after capacity became available.
- Total 500-order delivery completion about 60.30 seconds from workload start.

This verifies one controlled overload/recovery scenario, not a production SLO.

## 20. Failure handling and delivery semantics

### 20.1 RabbitMQ outage / publish failure

Unconfirmed or failed publication leaves the outbox event eligible for a later attempt according to current publisher behaviour. Attempt counts are recorded. Because the publisher transaction currently spans the confirm wait, long broker delays can hold database locks longer than desired.

### 20.2 Duplicate message delivery

Assume at-least-once transport. Duplicate dispatch messages re-enter the domain service, but the order lock and state checks prevent a second active reservation. Typed outcomes identify already-assigned and pending-offer cases.

Do not describe the transport as exactly-once. The goal is idempotent business effects.

### 20.3 No rider available

No false assignment is created. The order remains eligible for retry according to scheduler rules. A later retry can reserve a rider when capacity becomes available.

### 20.4 Offer rejection/expiry

The reserved slot is released once, then dispatch can try another rider.

### 20.5 AI provider failure

Support uses a safe fallback. Core order/payment/dispatch/delivery workflows do not depend on AI provider availability.

## 21. Test strategy and evidence

Test layers:
- Unit tests for service/domain behaviour.
- H2 default suite.
- PostgreSQL integration tests for locking, constraints and transactions.
- Redis GEO integration tests.
- RabbitMQ outbox/listener integration tests.
- Full evaluator end-to-end workflow.
- k6 controlled 200-order dispatch test.
- k6 500-order overload/recovery test.
- Four post-workload SQL invariant checks.

Latest reported suite:

| Profile | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| H2 | 122 | 0 | 0 | 22 |
| PostgreSQL + Redis + RabbitMQ | 122 | 0 | 0 | 0 |

The PostgreSQL test profile disables offer expiry for deterministic tests. The observed 14 aged pending fixture offers in `tomato_live_test` are expected under that profile. The workload database `tomato_live` had zero expired pending offers after the latest benchmark.

## 22. Known limitations and risks

| Area | Current state | Required work |
|---|---|---|
| Payment event concurrency | Same event ID across different orders can race on PK. | Deterministic conflict handling and concurrent tests. |
| Outbox transaction | Transaction remains open during broker confirm. | Evaluate claim/lease and safe retry. |
| AI abuse/cost controls | Core support implemented. | Rate limits, quotas, budgets, timeout/circuit breaker. |
| SSE fan-out | In-memory emitters. | Shared multi-instance event distribution and reconnect. |
| ETA | Straight-line estimate. | Road routing only if required by product. |
| OpenAPI | Not complete. | Generate `/docs`, verify contracts. |
| Production operations | Not complete. | Metrics, alerting, backups, restore drills, runbooks. |
| Capacity target | Controlled 200/500 tests only. | Realistic peak and sustained capacity tests. |

## 23. Stage 5D plan

Recommended sequence:

### 23.1 Security
- Audit every controller and method-level authorization rule.
- Review JWT key strength, expiry, issuer and rotation.
- Review webhook replay and concurrent event semantics.
- Confirm evaluator endpoint cannot be enabled in production accidentally.
- Add rate limits and request-size limits.
- Review CORS, TLS, error payloads and sensitive logging.

### 23.2 Reliability
- Fix payment event ID cross-order race.
- Review outbox transaction duration.
- Evaluate publisher claim/lease.
- Verify duplicate-safe consumers and retry/backoff policy.
- Define Redis outage/stale GEO behaviour.
- Define extended RabbitMQ outage behaviour.

### 23.3 Operations
- Liveness/readiness.
- Metrics for HTTP, DB pool, outbox lag, queue depth, dispatch latency, offer expiry, rider availability and AI fallback.
- Structured logs and correlation IDs.
- Dashboards and alerts.
- PostgreSQL backup/restore drills.
- Redis rebuild/persistence strategy.
- RabbitMQ durability and recovery settings.
- Runbooks for DB outage, queue backlog and dispatch starvation.

### 23.4 API contract
- Add OpenAPI.
- Verify route, request, response and error schema against controller/DTO code.
- Document roles, ownership, webhook signing and examples.

### 23.5 Deployment
- Build minimal production image.
- Externalize secrets.
- Separate dev/test/prod configuration.
- Decide managed PostgreSQL/Redis/RabbitMQ versus self-managed.
- Add TLS, DNS, deployment and rollback.
- Add CI tests, dependency/secret/image scans.
- Choose Kubernetes only if measured operational requirements justify it.

### 23.6 Final verification
- H2 and PostgreSQL integration suites.
- Evaluator E2E.
- 200- and 500-order tests.
- Four SQL invariants.
- Rabbit ready/dead queue drain.
- Restart/recovery and backup-restore checks.
- Record measured SLOs and resource needs.
- Do not claim 50,000 orders/day until realistic sustained and peak tests support it.

## 24. Engineering rules for future changes

1. PostgreSQL is business-state authority.
2. Redis GEO is candidate discovery only; revalidate in PostgreSQL.
3. Preserve order-row-then-rider-row lock order.
4. Rider load increment and pending offer insert remain atomic.
5. Capacity release remains idempotent.
6. Schema changes use Flyway migrations.
7. Keep Hibernate `ddl-auto=validate`.
8. Never commit `.env`, API keys or signing secrets.
9. RabbitMQ is not business-state authority.
10. Assume message delivery can repeat.
11. Keep AI outside the critical order/payment/dispatch path.
12. Distinguish test fixtures from live workload invariants.
13. Benchmark before claiming performance improvements.
14. Treat 50,000/day as a target until validated.
15. Do not split the monolith without a concrete operational reason.

## 25. Milestone status

| Stage | Scope | Status |
|---|---|---|
| 1 | Foundation, database, authentication, order creation | Complete |
| 2 | Payment webhook, location, Redis GEO, RabbitMQ/outbox, dispatch | Complete |
| 3 | Offer acceptance/rejection/expiry/reassignment | Complete |
| 4 | Delivery lifecycle, live tracking and ETA | Complete |
| 5A | AI-assisted support | Complete |
| 5B | Evaluator compatibility and full workflow | Complete |
| 5C | Load testing and tuning | Complete |
| 5D | Production readiness, OpenAPI, deployment, security review | Not started |

**Assessment:** The tested core workflow is functionally complete and has passed controlled concurrency and recovery scenarios. The application is not yet production-ready. Payment event concurrency, outbox transaction duration, AI controls, multi-instance tracking, operational readiness, deployment and target-scale validation remain open.

## Appendix A — infrastructure identifiers

```text
Redis GEO key: riders:geo

RabbitMQ exchange: tomato.dispatch
Routing key:       order.ready
Main queue:        tomato.dispatch.ready
Dead-letter ex:    tomato.dispatch.dlx
Dead-letter queue: tomato.dispatch.dead
```

## Appendix B — useful commands

```bash
docker compose up -d
docker compose ps

set -a && source .env && set +a
./mvnw spring-boot:run

./mvnw clean test

JWT_SECRET_BASE64='<test-secret>' \\
  ./mvnw -Dspring.profiles.active=postgres-test test

docker compose down

git status --short
git diff --stat
git diff --check
```
