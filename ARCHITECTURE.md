# Tomato Live — System Architecture

- **Last Updated:** 2026-12-25
- **Application:** Java 21 / Spring Boot 4.2.1 Modular Monolith with Split `api` / `worker` Execution Modes
- **Production API:** https://tomato-live-kappa.vercel.app
- **Health Endpoint:** https://tomato-live-kappa.vercel.app/actuator/health

> **Scope & Honesty Note:** 50,000 orders/day in a single city is the *design target*, not a claimed sustained cloud SLO. All test results, concurrency numbers, and deployment details below reflect actual verified code, automated suites, local load runs, and live cloud black-box QA runs.

---

## Table of Contents

1. [System Purpose & Core Invariants](#1-system-purpose--core-invariants)
2. [High-Level System & Deployment Diagrams](#2-high-level-system--deployment-diagrams)
3. [Modular Monolith & Split Execution Modes](#3-modular-monolith--split-execution-modes)
4. [Source-of-Truth Boundaries](#4-source-of-truth-boundaries)
5. [Relational Data Model & Schema Integrity](#5-relational-data-model--schema-integrity)
6. [End-to-End Workflows & Concurrency Control](#6-end-to-end-workflows--concurrency-control)
7. [Real-Time Tracking & Grounded AI Support](#7-real-time-tracking--grounded-ai-support)
8. [Configuration, Scheduling & Cloud Deployment](#8-configuration-scheduling--cloud-deployment)
9. [Architectural Trade-Offs](#9-architectural-trade-offs)
10. [Failure Modes & Recovery Semantics](#10-failure-modes--recovery-semantics)
11. [Verified Test, Load & Live QA Evidence](#11-verified-test-load--live-qa-evidence)
12. [Known Limitations & Future Hardening](#12-known-limitations--future-hardening)

---

## 1. System Purpose & Core Invariants

Tomato Live is a real-time food-order dispatch and rider-tracking backend built to coordinate customers, restaurants, and delivery riders under high concurrent order bursts.

The architecture is anchored on **five non-negotiable correctness invariants**:

1. **Single Assignment per Order:** An order must never have more than one active delivery or more than one `ACCEPTED` rider offer.
2. **Bounded Rider Capacity:** A rider's `current_load` must always satisfy `0 <= current_load <= capacity` — including slots reserved by `PENDING` offers awaiting acceptance.
3. **Exactly-Once Capacity Release:** Rejecting an offer, expiring an offer, or completing a delivery must decrement `riders.current_load` exactly once, even under concurrent or retried requests.
4. **No Lost Dispatch Intent:** Marking a paid order `READY` and recording its `ORDER_READY` dispatch event must commit atomically in PostgreSQL so broker downtime cannot drop an order.
5. **Idempotent External Boundaries:** Retried order creations, retried/replayed payment webhooks, and redelivered RabbitMQ messages must not create duplicate business side effects.

---

## 2. High-Level System & Deployment Diagrams

### 2.1 Production Cloud Topology (Singapore Co-Located)

All production services are co-located in Singapore (`sin1` / `sin` / `ap-southeast-1`) to keep cross-service database, cache, and broker round-trips low.

```mermaid
flowchart TB
    subgraph Clients["External Clients"]
        CUST["Customer App / SSE Client"]
        REST["Restaurant Client"]
        RIDER["Rider App (GPS + Offers)"]
        PAY["Payment Provider Webhook"]
    end

    subgraph Vercel["Vercel Custom Container Runtime (sin1)"]
        API["Spring Boot API (SPRING_PROFILES_ACTIVE=prod,api)<br/>REST Controllers + Security + SSE Emitters<br/>HikariCP max=5 | RabbitMQ AutoConfig Excluded"]
    end

    subgraph Fly["Fly.io Always-On Container (sin)"]
        WORKER["Spring Boot Worker (SPRING_PROFILES_ACTIVE=prod,worker)<br/>OutboxPublisher + OrderReadyListener (x4)<br/>DispatchRetryScheduler + OfferExpiryScheduler<br/>HikariCP max=10 | REST Controllers Disabled"]
    end

    subgraph DataPlane["Managed Cloud Data Plane (ap-southeast-1 / TLS)"]
        PG[("Neon PostgreSQL 18.7<br/>Authoritative State + Flyway V1-V4<br/>Pooled Runtime + Direct Flyway URL")]
        REDIS[("Upstash Redis (TLS :6379)<br/>GEO Index: riders:geo<br/>Pub/Sub: tomato:tracking:updates")]
        MQ[("CloudAMQP RabbitMQ (AMQPS :5671)<br/>Exchange: tomato.dispatch<br/>Queue: tomato.dispatch.ready<br/>DLQ: tomato.dispatch.dead")]
    end

    AI["OpenAI-Compatible Responses API<br/>(Optional; Grounded FALLBACK when unset)"]

    CUST -->|"HTTPS + JWT / SSE"| API
    REST -->|"HTTPS + JWT"| API
    RIDER -->|"HTTPS + JWT"| API
    PAY -->|"HTTPS + HMAC X-Signature"| API

    API -->|"JPA / JDBC (TLS)"| PG
    API -->|"GEOADD / GEOSEARCH / PUBLISH / SUBSCRIBE"| REDIS
    API -.->|"Optional HTTPS (15s timeout)"| AI

    WORKER -->|"FOR UPDATE / SKIP LOCKED (TLS)"| PG
    WORKER -->|"GEOSEARCH / PUBLISH"| REDIS
    WORKER -->|"Correlated Publisher Confirms"| MQ
    MQ -->|"4 Concurrent Consumers"| WORKER
```

### 2.2 End-to-End Dispatch, Offer & Live Tracking Sequence

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer
    participant R as Restaurant
    participant API as API Service (prod,api)
    participant PG as PostgreSQL (Authority)
    participant RD as Redis (GEO + Pub/Sub)
    participant W as Worker Service (prod,worker)
    participant MQ as RabbitMQ
    participant DR as Rider

    C->>API: POST /api/orders (Idempotency-Key)
    API->>PG: Snapshot menu prices + insert order & order_items
    API-->>C: 201 Created (PLACED, payment=PENDING)

    Note over API,PG: Signed HMAC-SHA256 webhook arrives
    API->>PG: Lock order -> Atomic claim payment_events -> payment=SUCCEEDED
    R->>API: POST /api/orders/{id}/status (ACCEPTED -> READY)
    API->>PG: TX: status=READY + order_events + outbox_events (ORDER_READY)
    API->>RD: After-commit PUBLISH tomato:tracking:updates

    W->>PG: OutboxPublisher: SELECT ... FOR UPDATE SKIP LOCKED (batch 100)
    W->>MQ: Publish ORDER_READY (wait correlated confirm)
    W->>PG: Mark outbox_events.published_at = NOW()

    MQ->>W: Deliver ORDER_READY to OrderReadyListener
    W->>RD: GEOSEARCH riders:geo around restaurant (5 km)
    loop Nearest candidate first
        W->>PG: TX: Lock order -> Lock rider -> Check online/fresh/load<cap -> load+1 -> Insert PENDING offer (30s)
        alt RESERVED
            Note over W: Stop scanning candidates
        else ORDER_ALREADY_ASSIGNED or PENDING_OFFER_EXISTS
            Note over W: Stop immediately (race resolved cleanly)
        else RIDER_UNAVAILABLE or RIDER_ALREADY_OFFERED
            Note over W: Advance to next candidate
        end
    end

    DR->>API: POST /api/riders/{id}/offers/{offerId}/accept
    API->>PG: TX: Lock order -> Lock offer -> ACCEPTED + Insert delivery (ASSIGNED)
    API->>RD: After-commit PUBLISH tomato:tracking:updates
    RD-->>API: Pub/Sub notification
    API-->>C: SSE event (ASSIGNED + rider snapshot)

    DR->>API: POST /api/riders/{id}/deliveries/{deliveryId}/pickup
    API->>PG: TX: order=PICKED_UP, delivery=PICKED_UP
    DR->>API: POST /api/riders/{id}/location (GPS ping)
    API->>PG: TX: Update rider_locations & last_seen_at
    API->>RD: After-commit GEOADD riders:geo + PUBLISH tracking update
    API-->>C: SSE event (live lat/lng + Haversine ETA)

    DR->>API: POST /api/riders/{id}/deliveries/{deliveryId}/complete
    API->>PG: TX: Lock delivery & rider -> DELIVERED + current_load - 1 (once)
    API->>RD: After-commit PUBLISH tomato:tracking:updates
    API-->>C: SSE terminal event (DELIVERED) & close stream
```

### 2.3 Order & Rider Offer State Machines

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PLACED : Customer POST /api/orders
    PLACED --> CANCELLED : Customer cancel (unpaid only)
    PLACED --> ACCEPTED : Restaurant (requires payment SUCCEEDED)
    ACCEPTED --> READY : Restaurant (commits ORDER_READY outbox)
    READY --> PICKED_UP : Assigned rider confirms pickup
    PICKED_UP --> DELIVERED : Assigned rider completes (load - 1)
    CANCELLED --> [*]
    DELIVERED --> [*]
```

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING : Atomic reservation (load + 1, TTL 30s)
    PENDING --> ACCEPTED : Rider accepts (creates delivery, keeps load)
    PENDING --> REJECTED : Rider rejects (load - 1, redispatch)
    PENDING --> EXPIRED : OfferExpiryScheduler after 30s (load - 1, redispatch)
    PENDING --> CANCELLED : Cancellation path (load - 1)
    ACCEPTED --> [*]
    REJECTED --> [*]
    EXPIRED --> [*]
    CANCELLED --> [*]
```

---

## 3. Modular Monolith & Split Execution Modes

Tomato Live is structured as a **single Maven codebase** with domain-oriented packages (`com.tomato.live.*`) that can run either as one local process or as two specialized production workloads driven solely by Spring profiles and conditional bean flags (`tomato.api.enabled`, `tomato.worker.enabled`).

### 3.1 Package & Module Map

| Package | Responsibility | Active Mode |
|---|---|---|
| `auth` | Customer registration (`CUSTOMER` only), login, HS256 JWT issuance | `api` |
| `security` | `SecurityConfig`, JWT decoder/encoder, role-to-authority mapping, stateless filter chain | `api` & `worker` (probes only in worker) |
| `user` | Shared user accounts (`users`), BCrypt password hashes, roles, enabled flags | `api` & `worker` |
| `customer` | Customer profile records and user ownership lookup | `api` |
| `restaurant` | Restaurant profile, active flag, coordinates, owner lookup | `api` & `worker` |
| `menu` | Menu items, server-side pricing (`BigDecimal`), availability | `api` |
| `order` | Order creation, SHA-256 idempotency, status transitions, `order_events` audit log | `api` & `worker` |
| `payment` | Raw-body HMAC-SHA256 webhook verification, atomic `payment_events` claim, `payments` updates | `api` |
| `rider` | Rider availability toggle, GPS location ingestion, heartbeat validation, `RiderGeoService`, `RiderAvailabilityService` | `api` & `worker` |
| `outbox` | `OutboxWriter`, `OutboxPublisher` (`FOR UPDATE SKIP LOCKED`), `OutboxPublisherScheduler` | Writer in `api`; Publisher in `worker` |
| `dispatch` | `DispatchRabbitConfig`, `OrderReadyListener`, `DispatchService`, `DispatchCandidateService`, `RiderOfferReservationService`, `RiderOfferService`, `OfferExpiryScheduler`, `DispatchRetryScheduler` | Offer APIs in `api`; Listeners/Schedulers in `worker` |
| `delivery` | Delivery creation, pickup confirmation, completion, idempotent capacity release | `api` |
| `tracking` | `TrackingController` (SSE), `TrackingService`, `DistanceCalculator` (Haversine), `TrackingEmitterRegistry`, `TrackingEventPublisher`, `TrackingPubSubConfig`, `TrackingBroadcastScheduler` | Publisher in `api` & `worker`; SSE/Sub in `api` |
| `support` | Grounded PostgreSQL `OrderSupportContext`, Haversine ETA guard, OpenAI Responses API client + `FALLBACK` | `api` |
| `eval` | Feature-flagged `POST /api/eval/actors` provisioning (disabled by default; requires both `tomato.api.enabled=true` and `eval.api.enabled=true`) | `api` (eval only) |
| `web` | `RootController` (`GET /`), global exception handling, standardized JSON error responses | `api` |

### 3.2 Execution Profile Matrix

| Capability | Local Default (unset) | Production API (`prod,api`) | Production Worker (`prod,worker`) |
|---|---|---|---|
| Public REST Controllers (`tomato.api.enabled`) | Enabled | Enabled | Disabled |
| Evaluator Controller (`eval.api.enabled`) | `false` (opt-in) | `${EVAL_API_ENABLED:false}` | Hard `false` |
| SSE Tracking & Redis Pub/Sub Subscriber | Enabled (30m timeout) | Enabled (240s timeout < Vercel 300s cap) | Disabled |
| RabbitMQ AutoConfig & Consumers | Enabled (4 consumers) | Excluded (`RabbitAutoConfiguration` excluded) | Enabled (4 consumers, AMQPS TLS) |
| `OutboxPublisherScheduler` | Enabled (200 ms, batch 100) | Disabled | Enabled (200 ms, batch 100) |
| `DispatchRetryScheduler` | Enabled (5,000 ms, batch 50) | Disabled | Enabled (5,000 ms, batch 50) |
| `OfferExpiryScheduler` | Enabled (1,000 ms) | Disabled | Enabled (1,000 ms) |
| HikariCP `maximum-pool-size` | Spring default (10) | `5` (tunable via `DB_POOL_MAX_SIZE`) | `10` (4 consumers + 4 scheduler threads) |
| Actuator Exposure | `health` | `health` (no details/components exposed) | `health` (probes on port `8081`) |

---

## 4. Source-of-Truth Boundaries

| Component | Authoritative For | Explicitly NOT Authoritative For |
|---|---|---|
| **PostgreSQL** | Users, roles, menus, orders, idempotency hashes, payments, payment event claims, rider online status, `last_seen_at`, `capacity`/`current_load`, offers, deliveries, `order_events`, `outbox_events` | High-speed proximity sorting |
| **Redis GEO (`riders:geo`)** | Approximate spatial proximity ranking around restaurant coordinates | Rider online status, heartbeat freshness, capacity, or assignment locks |
| **Redis Pub/Sub (`tomato:tracking:updates`)** | Low-latency cross-instance fan-out signal (`orderId` trigger) | Authoritative order/location payloads (subscribers re-read PostgreSQL snapshot) |
| **RabbitMQ** | Durable asynchronous transport & dead-letter routing for `ORDER_READY` events | Business state, deduplication, or exactly-once guarantees |
| **OpenAI Responses API** | Natural-language phrasing for customer support | Order status, payment status, rider coordinates, or ETA calculations |

Because Redis GEO and Pub/Sub are strictly non-authoritative:
- A stale rider remaining in `riders:geo` cannot be assigned — PostgreSQL revalidates `online = true`, `last_seen_at >= NOW() - 60s`, and `current_load < capacity` under a row lock.
- A dropped Pub/Sub signal never corrupts tracking state — every SSE connect/reconnect emits a fresh PostgreSQL snapshot, backed by a periodic broadcast scheduler (`tracking.broadcast.fixed-delay-ms=2000`).

---

## 5. Relational Data Model & Schema Integrity

Schema evolution is managed exclusively by **Flyway** (`V1`–`V4` in `src/main/resources/db/migration/`) with Hibernate locked to `spring.jpa.hibernate.ddl-auto=validate` and `spring.jpa.open-in-view=false`.

### 5.1 Entity-Relationship Diagram

```mermaid
erDiagram
    users ||--o| customers : "has profile"
    users ||--o| restaurants : "owns"
    users ||--o| riders : "has profile"

    restaurants ||--o{ menu_items : "offers"
    restaurants ||--o{ orders : "fulfills"
    customers ||--o{ orders : "places"
    riders ||--o{ orders : "assigned_rider_id"

    orders ||--|{ order_items : "contains (CASCADE)"
    menu_items ||--o{ order_items : "referenced by (SET NULL)"

    orders ||--o| payments : "paid by (UNIQUE order_id)"
    orders ||--o{ payment_events : "receives"
    payments ||--o{ payment_events : "linked to"

    orders ||--o{ rider_offers : "offered via"
    riders ||--o{ rider_offers : "receives"

    orders ||--o| deliveries : "fulfilled by (UNIQUE order_id)"
    riders ||--o{ deliveries : "delivers"

    riders ||--o| rider_locations : "latest GPS (PK=rider_id)"
    orders ||--o{ order_events : "audit trail"

    users {
        uuid id PK
        varchar email UK
        varchar password_hash
        varchar role "CUSTOMER|RESTAURANT|RIDER|ADMIN"
        boolean enabled
        timestamptz created_at
    }

    customers {
        uuid id PK
        uuid user_id UK
        varchar full_name
        varchar phone
    }

    restaurants {
        uuid id PK
        uuid user_id UK
        varchar name
        double latitude
        double longitude
        boolean active
    }

    menu_items {
        uuid id PK
        uuid restaurant_id FK
        varchar name
        numeric price
        boolean available
        timestamptz created_at
    }

    riders {
        uuid id PK
        uuid user_id UK
        varchar full_name
        int capacity "CHECK > 0"
        int current_load "CHECK 0..capacity"
        boolean online
        timestamptz last_seen_at
    }

    rider_locations {
        uuid rider_id PK
        double latitude "CHECK -90..90"
        double longitude "CHECK -180..180"
        timestamptz recorded_at
    }

    orders {
        uuid id PK
        uuid customer_id FK
        uuid restaurant_id FK
        varchar status "PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED"
        varchar payment_status "PENDING|SUCCEEDED|FAILED|REFUNDED"
        numeric total "CHECK >= 0"
        varchar idempotency_key "UQ(customer_id, idempotency_key)"
        varchar request_hash "SHA-256 (V2)"
        uuid assigned_rider_id FK
        double delivery_latitude
        double delivery_longitude
        timestamptz created_at
        timestamptz updated_at
    }

    order_items {
        uuid id PK
        uuid order_id FK
        uuid menu_item_id FK "nullable (V3)"
        varchar item_name "snapshot"
        int quantity "CHECK > 0"
        numeric unit_price "snapshot CHECK >= 0"
    }

    payments {
        uuid id PK
        uuid order_id UK
        numeric amount "CHECK >= 0"
        varchar status
        varchar provider_reference
        timestamptz created_at
    }

    payment_events {
        varchar id PK "provider event_id"
        uuid payment_id FK
        uuid order_id FK
        varchar event_type
        timestamptz processed_at
    }

    rider_offers {
        uuid id PK
        uuid order_id FK "UQ(order_id, rider_id)"
        uuid rider_id FK
        varchar status "PENDING|ACCEPTED|REJECTED|EXPIRED|CANCELLED"
        timestamptz expires_at
        timestamptz created_at
    }

    deliveries {
        uuid id PK
        uuid order_id UK
        uuid rider_id FK
        varchar status "ASSIGNED|PICKED_UP|DELIVERED"
        timestamptz assigned_at
        timestamptz picked_up_at
        timestamptz delivered_at
    }

    order_events {
        uuid id PK
        uuid order_id FK
        varchar event_type
        text description
        timestamptz created_at
    }

    outbox_events {
        uuid id PK
        varchar aggregate_type
        uuid aggregate_id
        varchar event_type
        text payload
        timestamptz created_at
        timestamptz published_at
        int attempts "CHECK >= 0"
    }
```

### 5.2 Flyway Migration Summary & Key Indexes

| Migration | Schema Additions | Indexes & Integrity Role |
|---|---|---|
| `V1__initial_schema.sql` | 13 core tables (`users` through `outbox_events`) | `uq_customer_idempotency`, `uq_order_rider_offer`, `deliveries.order_id UNIQUE`, `payments.order_id UNIQUE`, `chk_rider_load`, `idx_orders_customer`, `idx_orders_restaurant_status`, `idx_orders_dispatch`, `idx_offers_rider_status`, `idx_offers_expiry`, `idx_order_events_order`, `idx_outbox_unpublished` |
| `V2__add_menu_and_idempotency.sql` | `menu_items`, `orders.request_hash` (`VARCHAR(64)`) | `idx_menu_items_restaurant (restaurant_id, available)`, `idx_orders_idempotency (customer_id, idempotency_key)` |
| `V3__link_order_items_to_menu.sql` | Nullable `order_items.menu_item_id` FK (`ON DELETE SET NULL`) | `idx_order_items_menu_item` — preserves historical item name/price snapshots even if a menu item is deleted |
| `V4__delivery_tracking_indexes.sql` | Operational read indexes | `idx_deliveries_rider_status`, `idx_order_events_order_created`, `idx_orders_assigned_rider`, `idx_rider_locations_recorded_at` |

### 5.3 Authoritative Post-Workload SQL Invariants

Every load and QA verification checks these four SQL queries against PostgreSQL; all four must return `0`:

```sql
-- 1. Rider capacity is never negative or exceeded
SELECT COUNT(*) AS capacity_violations
FROM riders WHERE current_load < 0 OR current_load > capacity;

-- 2. No order has multiple deliveries
SELECT COUNT(*) AS duplicate_deliveries
FROM (SELECT order_id FROM deliveries GROUP BY order_id HAVING COUNT(*) > 1) q;

-- 3. No order has multiple accepted offers
SELECT COUNT(*) AS multiple_accepted_offers
FROM (SELECT order_id FROM rider_offers WHERE status = 'ACCEPTED' GROUP BY order_id HAVING COUNT(*) > 1) q;

-- 4. No expired pending offers remain open
SELECT COUNT(*) AS expired_pending_offers
FROM rider_offers WHERE status = 'PENDING' AND expires_at <= NOW();
```

---

## 6. End-to-End Workflows & Concurrency Control

### 6.1 Authentication, RBAC & Ownership

- **Stateless HS256 JWT** issued by `auth` (`issuer=tomato-live`, default TTL `PT15M`, signing key injected via `JWT_SECRET_BASE64`, passwords hashed with BCrypt cost 12).
- **Least-Privilege Registration:** `POST /api/auth/register` always creates `CUSTOMER` accounts.
- **Ownership Enforcement:** Every order, restaurant, rider location, offer, delivery, tracking stream, and support request verifies the authenticated principal owns the target entity (or holds `ADMIN` where permitted).
- **Evaluator Isolation:** `EvalController` uses `@ConditionalOnExpression("${tomato.api.enabled:true} and ${eval.api.enabled:false}")`. Production defaults `eval.api.enabled=${EVAL_API_ENABLED:false}` in `application-prod.properties` and forces `false` in `application-worker.properties`.

### 6.2 Idempotent Order Creation

1. `OrderService` computes a canonical SHA-256 `request_hash` over `(restaurantId, deliveryCoordinates, sorted(menuItemId, quantity))`.
2. Checks `(customer_id, idempotency_key)`:
   - Exists with matching hash -> returns `200 OK` with original order.
   - Exists with different hash -> returns `409 Conflict`.
3. Delegates creation to `OrderCreationWriter` in a **separate transaction** (`REQUIRES_NEW`) so that if two concurrent requests race on `uq_customer_idempotency`, the losing writer rolls back cleanly and the caller reloads the winning order to return `200 OK` or `409 Conflict` deterministically.
4. Prices are always loaded from `menu_items` (`BigDecimal`) and snapshotted onto `order_items`.

### 6.3 Payment Webhook Verification & Atomic Event Claiming

`POST /api/payments/webhook` is public (unauthenticated) and protected by cryptographic signature verification:

1. Reads the exact raw HTTP body bytes.
2. Parses `X-Signature: t=<unix seconds>,v1=<hex signature>`.
3. Enforces replay tolerance (`|now - t| <= 300s`).
4. Computes HMAC-SHA256 over `t + "." + rawBody` using `PAYMENT_WEBHOOK_SECRET` and compares in constant time; invalid signatures return `401 Unauthorized`.
5. Inside one PostgreSQL transaction:
   - Locks the target `orders` row (`FOR UPDATE`); missing orders return `404 Not Found`.
   - Atomically claims the provider event via:
     ```sql
     INSERT INTO payment_events (id, order_id, event_type)
     VALUES (:eventId, :orderId, :eventType)
     ON CONFLICT DO NOTHING
     ```
   - If `0` rows inserted, fetches the existing `payment_events` row:
     - Same `order_id` and `event_type` -> returns `200 OK` (`duplicate`).
     - Different `order_id` or `event_type` -> returns `409 Conflict` (prevents cross-order event reuse and eliminates the PK-collision `500` race).
   - Validates `amount` matches `orders.total`, upserts `payments`, links `payment_events.payment_id`, updates `orders.payment_status = SUCCEEDED`, and records an `order_events` entry.

### 6.4 Rider Location Ingestion & Redis GEO Synchronization

- `POST /api/riders/{id}/location` locks the rider row, validates coordinate bounds (`-90..90`, `-180..180`) and timestamp monotonicity (rejects stale/equal timestamps with `409 Conflict`), updates `rider_locations` and `riders.last_seen_at`, and updates `riders:geo` in Redis **after transaction commit** (`TransactionSynchronizationManager.registerSynchronization`).
- If the rider has an active assigned/picked-up delivery, also publishes a post-commit notification on `tomato:tracking:updates` so subscribed customer SSE streams receive live coordinates and updated ETA.
- Riders whose `last_seen_at` is older than `60 seconds` (`riders.availability.stale-after-seconds=60`) are excluded both during candidate filtering and during atomic reservation.

### 6.5 Transactional Outbox & RabbitMQ Topology

| RabbitMQ Resource | Name / Setting |
|---|---|
| Exchange | `tomato.dispatch` (direct, durable) |
| Routing Key | `order.ready` |
| Main Queue | `tomato.dispatch.ready` (durable, dead-lettered to DLX) |
| Dead-Letter Exchange | `tomato.dispatch.dlx` |
| Dead-Letter Routing Key | `dispatch.failed` |
| Dead-Letter Queue | `tomato.dispatch.dead` |
| Publisher Confirms | `correlated` + `publisher-returns=true` + `mandatory=true` |
| Listener Concurrency | `4` (`dispatch.listener.concurrency=4`) |
| Listener Retry | `max-retries=3`, exponential backoff `1000ms -> 2.0x -> 5000ms`, `default-requeue-rejected=false` (routes poison messages to DLQ) |

`OutboxPublisher` runs every `200 ms` in batches of `100` using `SELECT ... FROM outbox_events WHERE published_at IS NULL ORDER BY created_at LIMIT :batchSize FOR UPDATE SKIP LOCKED`. It attaches `x-tomato-publish-started-at` for delivery latency instrumentation, awaits the correlated broker confirm, verifies the message was acknowledged and not returned as unroutable, and updates `published_at` and `attempts`.

### 6.6 Atomic Rider Reservation, Lock Ordering & Typed Outcomes

`DispatchService` deliberately keeps candidate lookup (`Redis GEO` + snapshot availability filtering + excluding riders already in `rider_offers` for the order) **outside** any long database transaction. For each candidate nearest-first, it invokes `RiderOfferReservationService.reserve(orderId, riderId)`, which holds a short critical transaction with strict lock ordering:

```text
1. SELECT ... FROM orders WHERE id = :orderId FOR UPDATE        -- Lock 1: Order row
2. Verify status = 'READY', payment_status = 'SUCCEEDED',
   assigned_rider_id IS NULL, no existing PENDING offer
3. SELECT ... FROM riders WHERE id = :riderId FOR UPDATE        -- Lock 2: Rider row
4. Verify online = TRUE, last_seen_at >= NOW() - 60s,
   current_load < capacity, no prior offer for (order_id, rider_id)
5. UPDATE riders SET current_load = current_load + 1
   WHERE id = :riderId AND current_load < capacity
6. INSERT INTO rider_offers (..., status = 'PENDING', expires_at = NOW() + 30s)
7. COMMIT
```

**Why strict `orders -> riders` lock ordering matters:** Every concurrent dispatch worker, acceptance path, and retry scheduler acquires the order lock before the rider lock, eliminating AB/BA deadlocks under high contention.

**Typed Outcomes (`ReservationResult.Outcome`):**

| Outcome | Scope | `DispatchService` Action |
|---|---|---|
| `RESERVED` | Order & Rider | Stop — pending offer created |
| `ORDER_NOT_FOUND` | Order | Stop immediately |
| `ORDER_NOT_ELIGIBLE` | Order | Stop immediately (not `READY` or unpaid) |
| `ORDER_ALREADY_ASSIGNED` | Order | Stop immediately (another worker won) |
| `PENDING_OFFER_EXISTS` | Order | Stop immediately (prevents wasted candidate scans when retry races listener) |
| `RIDER_ALREADY_OFFERED` | Rider | Try next nearby candidate |
| `RIDER_NOT_FOUND` | Rider | Try next nearby candidate |
| `RIDER_UNAVAILABLE` | Rider | Try next nearby candidate (offline, stale, or full) |

### 6.7 Offer Acceptance, Rejection, Expiry & Recovery

- **Accept (`POST /api/riders/{id}/offers/{offerId}/accept`):** Locks order -> offer -> verifies `PENDING` and `expires_at > NOW()` -> marks offer `ACCEPTED`, sets `orders.assigned_rider_id`, inserts unique `deliveries` row (`ASSIGNED`), retains the already-reserved `current_load` slot, and triggers tracking Pub/Sub. Attempting to accept an expired offer returns `409 Conflict`.
- **Reject (`POST /api/riders/{id}/offers/{offerId}/reject`):** Transitions `PENDING -> REJECTED`, decrements `current_load` once, and invokes `DispatchService` to offer the next eligible rider.
- **Automatic Expiry (`OfferExpiryScheduler`, every `1,000 ms`):** Finds `PENDING` offers where `expires_at <= NOW()`, marks them `EXPIRED`, releases `current_load` once inside a transaction, and triggers redispatch.
- **Starvation Recovery (`DispatchRetryScheduler`, every `5,000 ms`, batch `50`):** Scans paid `READY` orders with `assigned_rider_id IS NULL` and no active `PENDING` offer, ensuring orders that initially found no free rider are automatically assigned once capacity frees up.
- **Delivery Pickup & Completion:** `pickup` transitions `READY -> PICKED_UP` (load unchanged). `complete` transitions `PICKED_UP -> DELIVERED` and decrements `riders.current_load` **once** guarded by status check + row lock; repeated completion requests cannot double-release capacity.

---

## 7. Real-Time Tracking & Grounded AI Support

### 7.1 Live SSE Tracking (`GET /api/orders/{id}/track`)

- **Authorization:** Strictly scoped to the authenticated customer who owns the order (`403` for other customers, `401` when unauthenticated).
- **Proxy-Safe Streaming Headers:** `Content-Type: text/event-stream`, `Cache-Control: no-cache, no-transform`, `X-Accel-Buffering: no`.
- **Reconnect Semantics:** Every SSE frame emits `retry: 3000` and monotonic event IDs; reconnecting with `Last-Event-ID` immediately delivers the authoritative PostgreSQL snapshot.
- **Cross-Instance Fan-Out (Redis Pub/Sub):** Because the API runs on Vercel (`prod,api`) while dispatch/expiry runs on Fly.io (`prod,worker`), post-commit writes on *either* service publish the `orderId` to Redis channel `tomato:tracking:updates`. API instances holding active `SseEmitter` subscribers for that `orderId` fetch a fresh `TrackingUpdate` from PostgreSQL and push it to the client.
- **Bounded Serverless Stream Timeout:** In `api` mode, `tracking.emitter.timeout-ms=240000` (4 minutes, safely below Vercel Hobby Fluid Compute's 300-second ceiling) so clients cleanly reconnect using `retry: 3000` before platform termination.
- **Cold-Start Readiness Fix (`TrackingPubSubConfig`):** `RedisMessageListenerContainer` defaults to Spring `SmartLifecycle` phase `Integer.MAX_VALUE`, which starts *after* Tomcat binds HTTP (`Integer.MAX_VALUE - 1`), creating a ~1.6 s cold-start window where `/actuator/health` returned `503`. Setting `container.setPhase(0)` ensures Upstash TLS Pub/Sub subscription completes before Tomcat opens the port.
- **ETA Calculation (`DistanceCalculator`):** Straight-line Haversine distance between fresh rider coordinates (`<= 60s` old) and delivery coordinates divided by `tracking.eta.average-speed-kmh=20` km/h.

### 7.2 Grounded AI Customer Support (`POST /api/support/ask`)

- Queries PostgreSQL with an explicit customer-ownership predicate (`OrderSupportContext`); returns `404` for unknown or unowned orders so cross-customer leakage is impossible.
- Computes ETA only when delivery status is `PICKED_UP` and rider location age is `<= 60s`.
- Sends the grounded snapshot to the OpenAI-compatible Responses API (`support.ai.timeout-seconds=15`) returning `answerSource: "AI"`.
- When `OPENAI_API_KEY` is blank or the upstream API fails/times out, returns a deterministic, factual, PostgreSQL-grounded response with `answerSource: "FALLBACK"`. Core order, payment, dispatch, and delivery flows have zero dependency on AI availability.

---

## 8. Configuration, Scheduling & Cloud Deployment

### 8.1 Tuned Runtime Parameters

| Property | Default / Tuned Value | Purpose |
|---|---|---|
| `outbox.publisher.batch-size` | `100` | Max unpublished outbox rows claimed per cycle |
| `outbox.publisher.fixed-delay-ms` | `200` | Outbox polling cadence |
| `dispatch.listener.concurrency` | `4` | Parallel RabbitMQ consumer threads (selected via 2/4/8 benchmark) |
| `spring.task.scheduling.pool.size` | `4` | Dedicated scheduler threads preventing retry/expiry from delaying outbox |
| `dispatch.search-radius-km` | `5.0` | Redis GEO search radius around restaurant |
| `dispatch.candidate-limit` | `100` | Max nearby riders returned per search |
| `dispatch.offer-timeout-seconds` | `30` | Offer acceptance window |
| `dispatch.expiry.fixed-delay-ms` | `1000` | Expiry sweep interval |
| `dispatch.retry.fixed-delay-ms` | `5000` | Unassigned `READY` order recovery cadence (batch `50`) |
| `riders.availability.stale-after-seconds` | `60` | Heartbeat freshness cutoff |
| `payments.webhook.tolerance-seconds` | `300` | HMAC replay window |

### 8.2 Production Deployment Footprint

| Service | Platform & Region | Artifact / Config | Operational Notes |
|---|---|---|---|
| Public API (`prod,api`) | Vercel Custom Container (`sin1`) | `Dockerfile.vercel`, `vercel.json` | Graceful shutdown (`25s`), `forward-headers-strategy=framework`, `HikariCP max=5`, `spring.flyway.url=${FLYWAY_DB_URL:${DB_URL}}` |
| Dispatch Worker (`prod,worker`) | Fly.io (`sin`) | `Dockerfile.worker`, `fly.toml` | `auto_stop_machines='off'`, `min_machines_running=1`, `/actuator/health/readiness` on port `8081`, `HikariCP max=10` |
| PostgreSQL | Neon (`ap-southeast-1`) | Postgres 18.7 (`neondb`) | PgBouncer pooled URL (`prepareThreshold=0`) for runtime; direct unpooled URL (`FLYWAY_DB_URL`) for Flyway advisory locks |
| Redis | Upstash (`ap-southeast-1`) | TLS (`:6379`) | `timeout=5s`, `connect-timeout=5s`, `lettuce.shutdown-timeout=100ms`, `spring.data.redis.repositories.enabled=false` |
| RabbitMQ | CloudAMQP (AMQPS TLS) | TLS (`:5671`) | Connected only by `prod,worker`; API never opens AMQP sockets |

---

## 9. Architectural Trade-Offs

| # | Decision | Chosen Approach | Alternative Considered | Rationale | Residual Cost / Mitigation |
|---|---|---|---|---|---|
| **1** | **Service Granularity** | Single modular monolith deployed in two profiles (`prod,api`, `prod,worker`) | Separate Order, Payment, Rider, and Dispatch microservices | Domain workflows share ACID transactions (order + outbox, reservation + load). Split profiles give independent scaling and serverless-compatible HTTP without distributed-transaction or RPC overhead. | Both workloads share one JAR and release cadence; clear package boundaries keep future extraction straightforward if needed. |
| **2** | **Concurrency & Locking Authority** | PostgreSQL row locks (`FOR UPDATE`), strict `orders -> riders` lock order, and `CHECK`/`UNIQUE` constraints | Redis distributed locks (Redlock / `SET NX`) | Redis locks can expire during GC pauses or fail over asynchronously, risking double-assignment or capacity overflow. PostgreSQL binds lock lifetime directly to the ACID transaction commit/rollback. | Higher DB lock contention under extreme fan-in; mitigated via short reservation transactions, `HikariCP` sizing, and `dispatch.listener.concurrency=4`. |
| **3** | **When to Reserve Rider Capacity** | Reserve `current_load + 1` at `PENDING` offer creation; release on reject/expiry/completion | Increment `current_load` only when rider accepts | Prevents two concurrent dispatches from offering the same rider their last free slot simultaneously, avoiding frustrating accept-time rejections and race-prone over-offering. | A slow/unresponsive rider temporarily ties up 1 slot for up to 30 seconds; mitigated by the 1-second `OfferExpiryScheduler`. |
| **4** | **Outbox Publication Transaction** | Hold `FOR UPDATE SKIP LOCKED` transaction across RabbitMQ correlated confirm wait | Two-phase claim/lease (`claimed_at`/`lease_until`) releasing DB locks before network I/O | Simpler crash-safe semantics with zero risk of double-claiming during normal broker latency (~tens of ms) and full rollback on broker outage. | Under prolonged broker stalls, DB row locks and connection-pool slots stay occupied until confirm timeout. Claim/lease is the next hardening step for higher scale. |
| **5** | **Spatial Indexing** | Redis GEO (`riders:geo`) for proximity ranking + PostgreSQL revalidation | PostgreSQL PostGIS `ST_DWithin` / GiST index | Rider GPS pings arrive every few seconds; Redis `GEOADD`/`GEOSEARCH` keeps hot spatial queries sub-millisecond and offloads geospatial math from PostgreSQL while PostgreSQL remains the source of truth. | Redis can be transiently stale or empty after a restart; mitigated by mandatory PostgreSQL freshness/capacity checks and automatic repopulation on the next 5s rider GPS ping. |
| **6** | **Real-Time Tracking Protocol** | Server-Sent Events (SSE) + Redis Pub/Sub (`tomato:tracking:updates`) | Bidirectional WebSockets | Customer tracking is strictly unidirectional server-to-client push. SSE works natively over standard HTTPS/Vercel edge proxies, supports automatic `Last-Event-ID` resume, and avoids sticky WebSocket load balancers. | Bounded 240s stream duration on Vercel Fluid Compute; clients seamlessly reconnect via `retry: 3000` and receive an instant DB snapshot. |
| **7** | **ETA Estimation** | Haversine straight-line distance ÷ configurable urban speed (`20 km/h`) | External routing API (Google Maps / OSRM / Mapbox) | Zero external latency, API cost, or third-party outage coupling inside hot tracking and support paths; fully deterministic for testing. | Straight-line ETA underestimates real road detours and traffic; acceptable for current scope and isolated behind `DistanceCalculator` for future swap-in. |
| **8** | **Message Delivery Semantics** | At-least-once RabbitMQ delivery + idempotent PostgreSQL consumers | Relying on broker deduplication / attempting exactly-once transport | True distributed exactly-once across PostgreSQL + RabbitMQ does not exist without two-phase commit penalties. Designing consumers around `orders` locks and typed outcomes makes duplicate delivery harmless. | Listeners must treat every message as potentially retried; enforced via integration tests for duplicate delivery and listener-vs-retry races. |
| **9** | **Cloud Hosting Split** | Vercel Custom Container (`prod,api`) + Fly.io always-on machine (`prod,worker`) | Single VM or Kubernetes cluster | Vercel's container runtime handles public HTTPS/TLS and zero-ops deploys cleanly for HTTP/SSE, while Fly.io provides an always-on stateful background process for RabbitMQ consumers and schedulers without K8s operational overhead. | Two deployment targets require keeping shared secrets (`DB_*`, `REDIS_*`, `PAYMENT_WEBHOOK_SECRET`) synchronized across Vercel and Fly.io. |
| **10** | **AI Support Grounding** | Backend-fetched PostgreSQL context + deterministic `FALLBACK` | LLM tool calling / direct database agent | Prevents prompt injection from accessing other customers' orders, guarantees zero hallucinated statuses/ETAs, and ensures `POST /api/support/ask` continues functioning even when `OPENAI_API_KEY` is unset or the LLM provider is down. | Less flexible than open-ended multi-step agent queries; intentionally prioritizes security, latency predictability, and cost control. |

---

## 10. Failure Modes & Recovery Semantics

| Failure Scenario | System Behavior | Recovery Mechanism |
|---|---|---|
| **RabbitMQ Temporarily Unavailable** | `READY` order commits safely with `outbox_events.published_at IS NULL`. `OutboxPublisher` fails/rolls back without marking published. | Automatic retry every `200 ms` once RabbitMQ recovers; zero lost orders. |
| **Unroutable RabbitMQ Message** | `publisher-returns=true` + `mandatory=true` flags return callback; event is not marked published. | Logged as error and retained in `outbox_events` for investigation/fix. |
| **Worker Crash Mid-Dispatch** | Unacknowledged RabbitMQ message is redelivered; rolled-back DB transaction releases any partial locks/load. | Idempotent `RiderOfferReservationService` processes redelivery safely; `DispatchRetryScheduler` catches any stranded `READY` order within `5 s`. |
| **All Riders Busy / Offline** | `DispatchService` finds no eligible candidate and acknowledges the RabbitMQ message without failing to DLQ. | `DispatchRetryScheduler` re-evaluates the order every `5 s` until a rider becomes free or comes online. |
| **Rider Ignores Offer** | Capacity slot remains reserved during the `30 s` window. | `OfferExpiryScheduler` expires the offer within `1 s` of deadline, decrements `current_load` once, and dispatches to the next rider. |
| **Poison / Malformed Broker Message** | Listener retries 3 times with exponential backoff (`1s -> 2s -> 4s`). | `default-requeue-rejected=false` routes message to `tomato.dispatch.dead` DLQ without blocking healthy orders. |
| **Duplicate Webhook / Order Retry** | Caught by `uq_customer_idempotency` + SHA-256 hash or atomic `payment_events` claim. | Same payload returns `200 OK`; conflicting payload or cross-order event reuse returns `409 Conflict`. |
| **OpenAI API Outage / Missing Key** | `SupportService` catches timeout (`15 s`) or HTTP error. | Returns deterministic PostgreSQL-grounded answer (`answerSource: "FALLBACK"`). |

---

## 11. Verified Test, Load & Live QA Evidence

### 11.1 Automated Test Suites

| Suite | Tests | Failures | Errors | Skipped | Duration | Key Coverage |
|---|---:|---:|---:|---:|---:|---|
| H2 (`./mvnw clean test`) | 131 | 0 | 0 | 23 | 24.2 s | Unit, controller security, API/worker split, idempotency, webhook signing, AI fallback |
| PostgreSQL 16 + Redis 7 + RabbitMQ 4 (`postgres-test`) | 131 | 0 | 0 | 0 | 35.2 s | Full transactional locking, concurrent webhook races, outbox confirms, GEO, SSE, **100-rider / 300-order concurrency test (`300/300` in `8.48 s`, 0 violations)** |

### 11.2 Local k6 Load & Overload Benchmarks

| Benchmark | Workload | Outcome | Key Measured Latencies | SQL Invariants (4 checks) |
|---|---|---|---|---|
| **Controlled 200-Order Run** (after concurrency=4, scheduler pool=4, typed outcomes) | 100 riders (cap 2), 200 concurrent orders | `200/200` assigned in `7.6 s`, `0` HTTP errors, Rabbit queues `0/0` | Listener p50/p95/p99/max: `59 / 118 / 143.1 / 160 ms` (tail max dropped from `645 ms`); k6 dispatch p95: `3,268.4 ms` | `0 / 0 / 0 / 0` |
| **500-Order Overload & Recovery** | 100 riders (cap 2 = 200 slots), 500 `READY` orders burst in ~2.9 s, 25 s saturation hold | Initial `200` assigned, `300` queued and recovered in 6 retry batches; `500/500` delivered in `60.3 s`; all riders returned to `load=0` | Waiting `300` orders assigned in `32.97 s` after capacity release | `0 / 0 / 0 / 0` |

### 11.3 Live Production Black-Box QA (`https://tomato-live-kappa.vercel.app`)

- **Functional E2E (Phases 1–11):** **44/44 checks passed** against live Vercel API + Fly.io Worker + Neon + Upstash + CloudAMQP — verifying cold-start `GET /actuator/health` (`200 UP`, `618 ms`), RBAC/ownership, idempotency, HMAC webhook verification, cross-cloud nearest-rider dispatch (`864 ms`), real 32-second offer expiry (`409`) & automatic reassignment, live SSE stream (`6` events, ETA `8 -> 3 min`, reconnect snapshot), delivery completion & capacity release, and grounded AI support.
- **Live Cloud Concurrency:**
  - **10 riders (cap 2) / 20 orders:** `20/20` assigned in `10.94 s`, API p50/p95 `237 / 421 ms`, dispatch p50/p95 `2,255 / 2,689 ms`, `0` 4xx/5xx, `0` duplicates, `0` capacity violations.
  - **25 riders (cap 2) / 50 orders:** `50/50` assigned in `23.06 s`, API p50/p95 `237 / 372 ms`, dispatch p50/p95 `3,740 / 4,897 ms`, `0` 4xx/5xx, `0` duplicates, `0` capacity violations.
  - Post-load authoritative Neon SQL invariant audit confirmed `0` duplicate deliveries, `0` duplicate accepted offers, `0` rider capacity violations, and `0` unpublished outbox events.

---

## 12. Known Limitations & Future Hardening

| Area | Current State | Recommended Next Step |
|---|---|---|
| **Outbox Lock Duration** | `FOR UPDATE SKIP LOCKED` transaction spans RabbitMQ publisher confirm wait | Introduce two-phase claim/lease columns (`claimed_at`, `lease_until`) if broker latency spikes under higher throughput |
| **Observability & Tracing** | Structured timing logs + Actuator `/actuator/health` probes | Add Micrometer/Prometheus metrics (protected behind internal auth), correlation IDs (`MDC`), and dashboards/alerts for outbox lag & DLQ depth |
| **AI Support Controls** | Grounded context, `15 s` timeout, deterministic fallback | Add per-customer rate limiting (e.g., Upstash Ratelimit), token budgets, and circuit breaker |
| **JWT Lifecycle** | Stateless 15-minute HS256 access tokens | Add refresh-token rotation, revocation list, and zero-downtime signing-key rotation (`kid`) |
| **API Specification** | Documented in `README.md` and `ARCHITECTURE.md` | Add `springdoc-openapi` (`/docs`) verified against controller DTOs |
| **Post-Evaluation Lockdown** | `EVAL_API_ENABLED=true` and evaluation `PAYMENT_WEBHOOK_SECRET` active for automated grading | Set `EVAL_API_ENABLED=false`, rotate `PAYMENT_WEBHOOK_SECRET` on Vercel & Fly.io, and redeploy once evaluation concludes |
