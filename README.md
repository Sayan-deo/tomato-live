# Tomato Live

**Real-Time Food Order Dispatch and Rider Tracking Platform**

Tomato Live is a Java 21 / Spring Boot 4.2.1 backend platform that automates food-order dispatch and provides real-time delivery tracking. It matches paid, ready orders with nearby available delivery riders using Redis GEO, enforces rider capacity and single-assignment invariants transactionally in PostgreSQL, and processes dispatch asynchronously via a transactional outbox and RabbitMQ.

- **Production API:** https://tomato-live-kappa.vercel.app
- **Health Check:** https://tomato-live-kappa.vercel.app/actuator/health
- **Repository:** https://github.com/Sayan-deo/tomato-live

---

## Table of Contents

- [Overview](#overview)
- [Architecture](#architecture)
- [Technology Stack](#technology-stack)
- [Core Features](#core-features)
- [Order Lifecycle](#order-lifecycle)
- [Getting Started](#getting-started)
- [Environment Configuration](#environment-configuration)
- [Running the Application](#running-the-application)
- [API Documentation](#api-documentation)
- [Authentication and Test Accounts](#authentication-and-test-accounts)
- [Testing and Verified Results](#testing-and-verified-results)
- [Feature Status](#feature-status)
- [AI Usage Log](#ai-usage-log)
- [Deployment](#deployment)

---

## Overview

Tomato Live is designed as a single-city food-delivery backend targeting 50,000 orders/day (design target; see [Testing and Verified Results](#testing-and-verified-results) for actual measured benchmarks).

Key engineering properties:

- Assigns the nearest eligible rider asynchronously without blocking HTTP order requests.
- Prevents duplicate order assignments and rider capacity overflow via PostgreSQL row locking (`FOR UPDATE`), conditional updates, and schema constraints (`UNIQUE`, `CHECK`).
- Uses Redis GEO strictly as a fast spatial candidate index while keeping PostgreSQL authoritative for all business state.
- Enforces idempotency for both order creation (`Idempotency-Key` + SHA-256 request fingerprint) and payment webhooks (atomic `payment_events` claim).
- Streams live order status, rider coordinates, and Haversine ETA updates to customers over Server-Sent Events (SSE) backed by Redis Pub/Sub across instances.

---

## Architecture

### High-Level Architecture

```mermaid
flowchart TD
    C["Customer / Restaurant / Rider"] --> API["Spring Boot API (prod,api on Vercel sin1)"]
    API --> AUTH["Spring Security + HS256 JWT"]
    API --> DB[("Neon PostgreSQL (ap-southeast-1)")]
    API --> REDIS[("Upstash Redis GEO & Pub/Sub (ap-southeast-1)")]
    API --> OUTBOX["Transactional Outbox (outbox_events)"]

    OUTBOX --> PUB["Outbox Publisher (FOR UPDATE SKIP LOCKED)"]
    PUB --> MQ["CloudAMQP RabbitMQ (AMQPS TLS)"]

    MQ --> WORKER["Spring Boot Worker (prod,worker on Fly.io sin)"]
    WORKER --> REDIS
    WORKER --> DB

    WORKER --> OFFER["Atomic Rider Reservation & 30s Offers"]
    OFFER --> RIDER["Rider Client"]

    RIDER --> API
    API --> SSE["SSE Tracking Endpoint (/api/orders/{id}/track)"]
    WORKER --> PUBSUB["Redis Pub/Sub (tomato:tracking:updates)"]
    API --> PUBSUB
    PUBSUB --> SSE

    SSE --> CUSTOMER["Customer Tracking Client"]
```

### Dispatch Workflow

1. A customer creates a menu-backed order via `POST /api/orders` with an `Idempotency-Key`. Server-side prices are snapshotted into `order_items`.
2. A payment provider delivers a signed `payment.succeeded` event to `POST /api/payments/webhook`. Signature, timestamp tolerance, amount, and event uniqueness are validated inside one database transaction.
3. The restaurant accepts the paid order (`PLACED -> ACCEPTED`) and marks it ready (`ACCEPTED -> READY`). Marking an order `READY` commits an `ORDER_READY` row to `outbox_events` in the same database transaction.
4. The background worker's `OutboxPublisher` claims unpublished outbox rows (`FOR UPDATE SKIP LOCKED`), publishes to RabbitMQ with correlated publisher confirms and mandatory return checks, and marks them published.
5. `OrderReadyListener` consumes the event, discovers nearby riders via Redis GEO around the restaurant's coordinates, and attempts atomic reservation (`orders` -> `riders` lock order) in PostgreSQL.
6. A `PENDING` offer expiring in 30 seconds is created while reserving one slot of `riders.current_load`.
7. The rider accepts (`ASSIGNED` delivery created) or rejects/lets the offer expire (`OfferExpiryScheduler` releases capacity and triggers redispatch to the next eligible rider).
8. After-commit Redis Pub/Sub events propagate status and rider-location changes to open SSE customer streams on the API service.

---

## Technology Stack

| Component | Technology |
|---|---|
| Language | Java 21 |
| Backend Framework | Spring Boot 4.2.1 (Spring WebMVC) |
| Build Tool | Maven Wrapper (`./mvnw`) |
| Authentication & Security | Spring Security 7, OAuth2 Resource Server, HS256 JWT, BCrypt (cost 12) |
| Primary Database | PostgreSQL (PostgreSQL 16 locally; Neon PostgreSQL 18.7 in production) |
| Persistence & Migrations | Spring Data JPA / Hibernate, Spring JDBC, Flyway (`V1`–`V4`) |
| Geospatial Index & Pub/Sub | Redis (Redis 7 locally; Upstash Redis over TLS in production) |
| Message Broker | RabbitMQ (RabbitMQ 4 locally; CloudAMQP AMQPS over TLS in production) |
| Real-Time Tracking | Server-Sent Events (`SseEmitter`) + Redis Pub/Sub |
| AI Support Integration | OpenAI-compatible Responses API with deterministic grounded fallback |
| Containerization | Multi-stage Docker (`Dockerfile.vercel`, `Dockerfile.worker`) |
| Cloud Deployment | Vercel Custom Container Runtime (`sin1`) + Fly.io Worker (`sin`) |
| Automated & Load Testing | JUnit 5, Spring Boot Test, MockMvc, H2, PostgreSQL, k6 |

---

## Core Features

### 1. Authentication and Authorization
- Stateless HS256 JWT authentication via Spring Security OAuth2 Resource Server.
- Role-based access control for `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN`.
- Public registration (`POST /api/auth/register`) creates `CUSTOMER` accounts only; elevated roles cannot be self-selected.
- Strict resource-ownership checks on orders, restaurants, rider locations, rider offers, deliveries, tracking streams, and support queries.

### 2. Order Management and Idempotency
- Menu-backed server-side price calculation and historical item snapshots (`order_items`).
- PostgreSQL-enforced idempotency on `(customer_id, idempotency_key)` with SHA-256 request fingerprinting: identical retries return `200 OK` with the original order; differing payloads under the same key return `409 Conflict`.
- Authenticated order retrieval (`GET /api/orders/{id}`) restricted to the owning customer, owning restaurant, assigned rider, or admin.

### 3. Payment Webhook Processing
- Public `POST /api/payments/webhook` endpoint verifying `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256>` against the exact raw request body within a 300-second replay window.
- Single-transaction processing: locks the order row, atomically claims the provider event (`ON CONFLICT DO NOTHING`), validates payment amount against `orders.total`, records `payments`, and updates `orders.payment_status = SUCCEEDED`.
- Duplicate deliveries return `200 OK` (`duplicate`); cross-order or mismatched-type event ID reuse returns `409 Conflict`.

### 4. Rider Location and Availability
- `POST /api/riders/{id}/location` validates coordinates and timestamp bounds, rejects stale/out-of-order updates (`409`), locks the rider row, updates PostgreSQL (`rider_locations`, `riders.last_seen_at`), and synchronizes Redis GEO after commit.
- Riders without a heartbeat for more than 60 seconds are excluded from candidate selection and atomic reservation.

### 5. Asynchronous Dispatch and Concurrency Control
- Transactional outbox (`outbox_events`) decoupled from HTTP requests and published via RabbitMQ (`tomato.dispatch` / `tomato.dispatch.ready` + dead-letter queue `tomato.dispatch.dead`).
- Consistent lock ordering (`orders` -> `riders` -> `rider_offers`) prevents deadlocks across concurrent workers.
- Database constraints (`CHECK (current_load >= 0 AND current_load <= capacity)`, `UNIQUE (order_id, rider_id)` on `rider_offers`, `UNIQUE (order_id)` on `deliveries`) enforce correctness beyond Java checks.
- `OfferExpiryScheduler` expires unanswered offers after 30 seconds, releases reserved capacity once, and dispatches to the next eligible rider; `DispatchRetryScheduler` recovers `READY` orders that had no eligible candidates.

### 6. Real-Time SSE Tracking
- `GET /api/orders/{id}/track` streams `text/event-stream` updates with proxy-safe headers (`Cache-Control: no-cache, no-transform`, `X-Accel-Buffering: no`), reconnect hints (`retry: 3000`), and periodic heartbeats.
- Emits the authoritative snapshot immediately on connect and on `Last-Event-ID` reconnect, plus real-time updates on rider location pings and status changes via Redis Pub/Sub.

### 7. AI-Powered Customer Support
- `POST /api/support/ask` queries PostgreSQL for the authenticated customer's authoritative `OrderSupportContext` (returning `404` for unknown or unowned orders).
- Computes Haversine distance and ETA strictly from fresh rider coordinates (when `PICKED_UP` and location age <= 60s), never inventing a rider, location, or ETA.
- Sends the grounded context to the configured OpenAI-compatible Responses API (`source: "AI"`), and falls back deterministically to a grounded status/ETA answer (`source: "FALLBACK"`) when `OPENAI_API_KEY` is unset or the provider is unavailable.

---

## Order Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> CANCELLED : Customer cancel (unpaid only)
    PLACED --> ACCEPTED : Restaurant (requires payment SUCCEEDED)
    ACCEPTED --> READY : Restaurant (writes ORDER_READY outbox event)
    READY --> PICKED_UP : Assigned rider confirms pickup
    PICKED_UP --> DELIVERED : Assigned rider completes delivery (releases capacity)
```

Invalid transitions return `409 Conflict` (or `400 Bad Request` for unsupported restaurant status targets) and every valid state transition is recorded in `order_events`.

---

## Getting Started

### Prerequisites

- Java 21
- Docker and Docker Compose (for local PostgreSQL 16, Redis 7, and RabbitMQ 4)
- Maven Wrapper (`./mvnw` is included)

### Clone the Repository

```bash
git clone https://github.com/Sayan-deo/tomato-live.git
cd tomato-live
```

### Configure Environment Variables

```bash
cp .env.example .env
```

Generate a 32-byte base64 JWT secret and set it in `.env`:

```bash
openssl rand -base64 32
```

Never commit `.env` or real credentials.

### Start Local Infrastructure

```bash
docker compose up -d
```

This starts PostgreSQL (`localhost:5433`), Redis (`localhost:6379`), and RabbitMQ (`localhost:5672`, management UI `localhost:15672`).

### Build and Run Migrations

```bash
./mvnw clean package
```

Flyway migrations (`V1`–`V4` in `src/main/resources/db/migration/`) run automatically on startup and Hibernate runs with `ddl-auto=validate`.

---

## Environment Configuration

See [`.env.example`](.env.example) for the complete reference. Key variables:

```dotenv
# Execution Profile
# Local single-process (API + Worker): leave unset
# Production API (Vercel):             SPRING_PROFILES_ACTIVE=prod,api
# Production Worker (Fly.io):          SPRING_PROFILES_ACTIVE=prod,worker
SPRING_PROFILES_ACTIVE=

PORT=8080

# PostgreSQL (use FLYWAY_DB_URL for direct/unpooled connection when DB_URL uses a pooler)
DB_URL=jdbc:postgresql://localhost:5433/tomato_live
FLYWAY_DB_URL=
DB_USERNAME=tomato
DB_PASSWORD=change_me

# JWT HS256 secret (base64-encoded >= 32 bytes)
JWT_SECRET_BASE64=replace_with_generated_secret

# Payment webhook HMAC-SHA256 secret
PAYMENT_WEBHOOK_SECRET=replace_with_strong_webhook_secret
PAYMENT_WEBHOOK_TOLERANCE_SECONDS=300

# Redis (TLS enabled by default in prod profile)
REDIS_HOST=localhost
REDIS_PORT=6379
REDIS_USERNAME=default
REDIS_PASSWORD=change_me
REDIS_SSL_ENABLED=false

# RabbitMQ (required in worker mode; AMQPS port 5671 + TLS in prod profile)
RABBITMQ_HOST=localhost
RABBITMQ_PORT=5672
RABBITMQ_USERNAME=tomato
RABBITMQ_PASSWORD=change_me
RABBITMQ_VIRTUAL_HOST=/
RABBITMQ_SSL_ENABLED=false

# AI Customer Support (optional; deterministic grounded fallback when blank)
OPENAI_API_KEY=

# Evaluator API (disabled by default; enable only for evaluation deployments)
EVAL_API_ENABLED=false
```

---

## Running the Application

### Local Single-Process Mode (API + Worker Together)

```bash
set -a && source .env && set +a
./mvnw spring-boot:run
```

Runs on `http://localhost:8080` with both HTTP APIs and background dispatch workers enabled.

### Split Production Modes

- **API Mode (`prod,api` — deployed via `Dockerfile.vercel`):**
  Exposes HTTP REST APIs, SSE tracking, and `/actuator/health`. Excludes RabbitMQ auto-configuration and disables all worker schedulers/listeners.
  ```bash
  SPRING_PROFILES_ACTIVE=prod,api java -jar target/tomato-live-0.0.1-SNAPSHOT.jar
  ```
- **Worker Mode (`prod,worker` — deployed via `Dockerfile.worker`):**
  Runs `OutboxPublisherScheduler`, `OrderReadyListener`, `DispatchRetryScheduler`, and `OfferExpiryScheduler`. Disables all public REST API controllers and SSE emitters; exposes only `/actuator/health` probes on port `8081`.
  ```bash
  SPRING_PROFILES_ACTIVE=prod,worker PORT=8081 java -jar target/tomato-live-0.0.1-SNAPSHOT.jar
  ```

---

## API Documentation

**Base URL:** `https://tomato-live-kappa.vercel.app`

| Method | Endpoint | Auth / Role | Description |
|---|---|---|---|
| `GET` | `/` | Public | Service metadata (`application`, `description`, `status`, `version`, `health`, `authentication`) |
| `GET` | `/actuator/health` | Public | Health & readiness status (`liveness` and `readiness` probes also available) |
| `POST` | `/api/auth/register` | Public | Register a `CUSTOMER` account |
| `POST` | `/api/auth/login` | Public | Authenticate and receive an HS256 JWT |
| `POST` | `/api/orders` | `CUSTOMER` + `Idempotency-Key` | Create a menu-backed order (returns `id`, `status`, `total`, `items`) |
| `GET` | `/api/orders/{id}` | Owner / Assigned Rider / `ADMIN` | Retrieve order details (`id`, `status`, `paymentStatus`, `total`, `assignedRiderId`) |
| `POST` / `PATCH` | `/api/orders/{id}/status` | `RESTAURANT` | Transition paid order `PLACED -> ACCEPTED -> READY` |
| `POST` | `/api/orders/{id}/cancel` | `CUSTOMER` | Cancel an unpaid `PLACED` order |
| `POST` | `/api/payments/webhook` | Public + HMAC `X-Signature` | Process `payment.succeeded` events idempotently |
| `POST` | `/api/riders/{id}/location` | `RIDER` | Ingest GPS location, update heartbeat and Redis GEO |
| `PATCH` | `/api/riders/{id}/availability` | `RIDER` | Toggle rider online/offline status |
| `GET` | `/api/riders/nearby` | `RESTAURANT` / `ADMIN` | Query nearby eligible riders from Redis GEO + PostgreSQL |
| `GET` | `/api/riders/{id}/offers` | `RIDER` | List pending offers (`{ "offers": [{ "offer_id", "order_id" }] }`) |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | `RIDER` | Atomically accept a pending offer and create a delivery |
| `POST` | `/api/riders/{id}/offers/{offerId}/reject` | `RIDER` | Reject a pending offer, release capacity, and trigger redispatch |
| `GET` | `/api/riders/{id}/deliveries` | `RIDER` | List deliveries assigned to the rider |
| `POST` | `/api/riders/{id}/deliveries/{deliveryId}/pickup` | `RIDER` | Confirm order pickup (`READY -> PICKED_UP`) |
| `POST` | `/api/riders/{id}/deliveries/{deliveryId}/complete` | `RIDER` | Complete delivery (`PICKED_UP -> DELIVERED`) and release rider capacity |
| `GET` | `/api/orders/{id}/track` | `CUSTOMER` | Subscribe to live SSE tracking (`text/event-stream`) |
| `POST` | `/api/support/ask` | `CUSTOMER` | Submit a grounded customer-support question for an owned order |
| `POST` | `/api/eval/actors` | Public when `EVAL_API_ENABLED=true` | Provision disposable test customers, restaurants (with menu items), riders, and JWTs |

*(Note: OpenAPI/Swagger UI at `/docs` is not currently installed.)*

### Quick Live Check

```bash
curl https://tomato-live-kappa.vercel.app/
curl https://tomato-live-kappa.vercel.app/actuator/health
```

---

## Authentication and Test Accounts

All protected endpoints require a bearer JWT:

```http
Authorization: Bearer <JWT_TOKEN>
```

- **No hardcoded credentials** are committed to the repository.
- **Customer self-registration:** Create a customer anytime via `POST /api/auth/register` and sign in via `POST /api/auth/login`.
- **Evaluator provisioning:** When `EVAL_API_ENABLED=true` (enabled in the evaluation deployment), call `POST /api/eval/actors` to generate isolated `CUSTOMER`, `RESTAURANT` (with 2 menu items each), and `RIDER` accounts with valid JWTs and configured `rider_capacity`:

```bash
curl -X POST https://tomato-live-kappa.vercel.app/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{
    "riders": 3,
    "restaurants": 1,
    "customers": 1,
    "near": { "lat": 26.9124, "lng": 75.7873 },
    "rider_capacity": 2
  }'
```

*(Note: `POST /api/eval/actors` provisions Customer, Restaurant, and Rider roles; Admin accounts are provisioned separately outside public APIs.)*

---

## Testing and Verified Results

### Automated Test Suites

Run the default H2 suite:

```bash
./mvnw clean test
```

Run the full integration suite against local PostgreSQL 16, Redis 7, and RabbitMQ 4 (`docker compose up -d` first):

```bash
JWT_SECRET_BASE64="MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=" \
./mvnw -Dspring.profiles.active=postgres-test test
```

| Suite | Tests Run | Failures | Errors | Skipped | Duration |
|---|---:|---:|---:|---:|---:|
| H2 (`./mvnw clean test`) | 131 | 0 | 0 | 23 | 24.2 s |
| PostgreSQL 16 + Redis 7 + RabbitMQ 4 (`postgres-test`) | 131 | 0 | 0 | 0 | 35.2 s |

The `postgres-test` suite includes `EvaluatorWorkflowIntegrationTest.dispatches300OrdersAcross100RidersWithinTwoMinutesWithoutViolations`, which provisions **100 riders (capacity 3)** via `POST /api/eval/actors`, concurrently creates/pays/readies/dispatches/accepts **300 orders** in **`8.48 s`**, and asserts **0 duplicate deliveries**, **0 duplicate accepted offers**, and **0 rider capacity violations**.

### Live Production QA & Concurrency Results (`https://tomato-live-kappa.vercel.app`)

Executed as black-box HTTP tests against the live Vercel API + Fly.io Worker + Neon Postgres + Upstash Redis + CloudAMQP deployment:

- **End-to-End Functional QA (Phases 1–11):** **44/44 checks passed** — including cold-start `GET /actuator/health` (`200 UP`), JWT RBAC/ownership (`401`/`403`), idempotent order creation & `409` conflict, HMAC webhook verification (`401` invalid, `200` processed/duplicate), live cross-cloud nearest-rider dispatch (`864 ms`), real 32-second offer expiry (`409`) and automatic next-rider reassignment, live SSE tracking (`6` events with live ETA drop `8 -> 3 min` and reconnect snapshot), delivery completion + capacity release, and grounded AI support.
- **Live Concurrency Benchmarks:**

| Live Stage | Orders Assigned | Duplicate Assignments | Capacity Violations | HTTP 4xx / 5xx | Elapsed | API p50 / p95 | Dispatch p50 / p95 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 10 riders (cap 2) / 20 orders | 20 / 20 (100%) | 0 | 0 | 0 / 0 | 10.94 s | 237 ms / 421 ms | 2,255 ms / 2,689 ms |
| 25 riders (cap 2) / 50 orders | 50 / 50 (100%) | 0 | 0 | 0 / 0 | 23.06 s | 237 ms / 372 ms | 3,740 ms / 4,897 ms |

Authoritative post-load SQL checks in Neon confirmed `0` duplicate deliveries, `0` duplicate accepted offers, `0` rider capacity violations, and `0` unpublished outbox events.

*(The 100-rider / 300-order concurrency test was verified locally against PostgreSQL + Redis + RabbitMQ in `8.48 s` and via local k6 load scripts in `load-tests/`; it was not fired as a 300-order burst against the live free-tier Upstash/CloudAMQP accounts.)*

---

## Feature Status

| Feature | Status |
|---|---|
| Public Root (`GET /`) & Health Probes (`/actuator/health`) | Implemented & verified live |
| JWT Authentication & RBAC | Implemented & verified live |
| Order Management & Idempotency | Implemented & verified live |
| Payment Webhook (HMAC-SHA256 + Atomic Event Claim) | Implemented & verified live |
| Redis GEO Location & 60s Stale Rider Exclusion | Implemented & verified live |
| Asynchronous Dispatch & Transactional Outbox | Implemented & verified live |
| Rider Offer Management, 30s Expiry & Reassignment | Implemented & verified live |
| Rider Capacity Enforcement & Delivery Lifecycle | Implemented & verified live |
| Live SSE Order Tracking (Redis Pub/Sub + Reconnect) | Implemented & verified live |
| AI Customer Support (Grounded Responses API + Deterministic Fallback) | Implemented & verified live (`FALLBACK` active when `OPENAI_API_KEY` is unset) |
| Evaluator Actor API (`POST /api/eval/actors`) | Implemented & enabled in evaluation deployment (`EVAL_API_ENABLED=true`) |
| Production API Deployment (`prod,api`) | Live on Vercel (`sin1`) |
| Production Worker Deployment (`prod,worker`) | Live & always-on on Fly.io (`sin`) |
| 100-Rider / 300-Order Concurrency Test | Passed in PostgreSQL + Redis + RabbitMQ suite (`300/300` in `8.48 s`); 10/20 & 25/50 verified live |
| OpenAPI / Swagger UI (`/docs`) | Not implemented |

---

## AI Usage Log

AI tools were used as development and QA assistants during the implementation of Tomato Live:

| Area | AI Assistance |
|---|---|
| Architecture & Deployment | Split API/Worker profiling (`prod,api` vs `prod,worker`), Dockerfiles, Vercel & Fly.io deployment setup |
| Backend Implementation | Spring Boot controllers, services, transactional locking patterns, Redis GEO & Pub/Sub integration |
| Database & Migrations | PostgreSQL schema constraints, Flyway `V1`–`V4` migrations, and direct vs pooled Neon configuration |
| Security & Correctness | JWT resource server setup, HMAC-SHA256 webhook verification, atomic payment event claiming |
| Testing & QA | Integration tests, k6 load scripts, black-box live QA verification, and performance diagnostics |
| Documentation | README updates grounded in verified code, test outputs, and live deployment checks |

All generated code, migrations, and deployment configurations were reviewed, tested against real PostgreSQL, Redis, and RabbitMQ instances, and verified against the live deployment.

---

## Deployment

All production components are co-located in Singapore for low cross-service latency:

| Component | Provider & Region | Details |
|---|---|---|
| Public API (`prod,api`) | Vercel Custom Container Runtime (`sin1`) | Built from [`Dockerfile.vercel`](Dockerfile.vercel) and [`vercel.json`](vercel.json); https://tomato-live-kappa.vercel.app |
| Background Worker (`prod,worker`) | Fly.io (`sin`) | Always-on machine built from [`Dockerfile.worker`](Dockerfile.worker) and [`fly.toml`](fly.toml) |
| PostgreSQL | Neon (`ap-southeast-1`) | Pooled runtime (`prepareThreshold=0`) + direct Flyway URL (`FLYWAY_DB_URL`) |
| Redis (GEO + Pub/Sub) | Upstash Redis (`ap-southeast-1`) | Managed Redis over TLS (`REDIS_SSL_ENABLED=true`) |
| RabbitMQ | CloudAMQP (AMQPS TLS) | Managed broker on port `5671` (`RABBITMQ_SSL_ENABLED=true`) |

All secrets and credentials are supplied through Vercel and Fly.io environment variables and are never committed to Git.
