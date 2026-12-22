# Tomato Live

**A real-time food delivery backend focused on reliable order creation, payment processing, and intelligent rider dispatch.**

Tomato Live is a Java-based backend project designed around the operational requirements of a single-city food delivery platform handling a target volume of **50,000 orders per day**. Its core objective is to support reliable order processing and, as the platform develops, assign the nearest available rider when an order is ready while preventing duplicate assignments and rider-capacity violations.

> **Project status:** Stages 1–4 are implemented: authentication, menu-backed idempotent orders, signed payment webhooks, order lifecycle enforcement, rider location and availability, Redis GEO discovery, transactional outbox and RabbitMQ dispatch, rider offers and expiry, delivery pickup/completion, exactly-once capacity release, order history, and customer SSE tracking with ETA estimates. AI-assisted support, evaluator compatibility, load simulation, and deployment/documentation hardening remain outstanding. The 50,000-orders-per-day figure is a target, not a measured throughput claim.

---

## Table of Contents

- [Project Goals](#project-goals)
- [Technology Stack](#technology-stack)
- [Architecture and Design Approach](#architecture-and-design-approach)
- [Implemented Functionality](#implemented-functionality)
- [Database](#database)
- [API Endpoints](#api-endpoints)
- [Authentication and Authorization](#authentication-and-authorization)
- [Order Creation and Idempotency](#order-creation-and-idempotency)
- [Payments, Dispatch, and Delivery](#payments-dispatch-and-delivery)
- [Live Tracking and ETA](#live-tracking-and-eta)
- [Testing and Verification](#testing-and-verification)
- [Local Development Setup](#local-development-setup)
- [Configuration](#configuration)
- [Running the Application](#running-the-application)
- [Running Tests](#running-tests)
- [Project Structure](#project-structure)
- [Planned Work](#planned-work)
- [Engineering Priorities](#engineering-priorities)

---

## Project Goals

The target platform is designed to support:

- A target workload of 50,000 orders per day in one city.
- Reliable order creation with client-provided idempotency keys.
- Payment confirmation through a signed webhook.
- A controlled order state machine.
- Rider location ingestion and availability tracking.
- Asynchronous dispatch when an order becomes ready.
- Assignment of the nearest eligible rider.
- Protection against assigning one order to multiple riders or exceeding rider capacity.
- Live customer tracking and estimated arrival times.
- An AI-assisted support endpoint that answers questions using actual order data.

These are the overall product goals. Not all of these capabilities have been implemented yet; see [Planned Work](#planned-work).

## Technology Stack

| Area | Technology |
|---|---|
| Language | Java 21 |
| Application framework | Spring Boot 4.2.1 |
| Build | Maven |
| API | Spring WebMVC |
| Security | Spring Security, OAuth2 Resource Server, JWT |
| Persistence | Spring Data JPA, Hibernate |
| Database | PostgreSQL 16 |
| Schema migrations | Flyway |
| Validation | Jakarta Bean Validation |
| Local infrastructure | Docker Compose |
| Cache and geospatial lookup | Redis 7 (GEO) |
| Asynchronous messaging | RabbitMQ 4 |
| Test database | H2 |
| Integration testing | JUnit 5, Spring Boot Test, MockMvc |

The project uses a modular Spring Boot application. The current implementation does not require splitting the backend into independently deployed microservices.

## Architecture and Design Approach

The application is being developed as a modular monolith. Domain responsibilities are separated into packages while the application remains a single deployable Spring Boot service.

Current implemented request flow:

```text
Client
  |
  | POST /api/auth/register or /api/auth/login
  v
Authentication Controller
  |
  v
Authentication Service
  |
  v
Spring Security + JWT

Client
  |
  | POST /api/orders
  | Authorization: Bearer <JWT>
  | Idempotency-Key: <key>
  v
Order Controller
  |
  v
Order Service
  |
  +--> Customer Repository
  |
  +--> Idempotency lookup and request-hash comparison
  |
  v
Order Creation Writer
  |
  +--> Active Restaurant lookup
  |
  +--> Menu Item validation and database pricing
  |
  +--> Order and Order Item persistence
  |
  v
PostgreSQL
```

The order writer is separated into its own Spring service and transaction boundary. This allows a database uniqueness conflict to be raised and rolled back before the calling service attempts to recover the already-created order.

### Design principles

- Validate input at the API boundary.
- Derive prices from persisted menu data, not client-supplied prices.
- Use database constraints as the final guard against duplicate idempotency keys.
- Keep order creation transactional.
- Keep authentication stateless through signed JWT access tokens.
- Use Flyway migrations as the source of truth for the relational schema.
- Verify database-dependent behaviour against PostgreSQL, not only an in-memory database.

---

## Implemented Functionality

### 1. Application and database foundation

- Spring Boot application configured for Java 21.
- Maven Wrapper included for repeatable builds.
- PostgreSQL 16 configured through Docker Compose.
- PostgreSQL development database configured separately from the PostgreSQL integration-test database.
- Flyway configured to manage schema changes.
- Hibernate configured with `ddl-auto=validate`, so the application validates mappings against the migrated schema rather than generating the schema automatically.
- H2 configured for the default test profile.

### 2. Database schema and migrations

Four Flyway migrations have been applied successfully:

| Migration | Description |
|---|---|
| `V1__initial_schema.sql` | Initial relational schema for users, customers, restaurants, riders, orders, order items, payments, payment events, rider locations, rider offers, deliveries, order events, and outbox events. |
| `V2__add_menu_and_idempotency.sql` | Adds menu items, an order request hash, and an idempotency lookup index. |
| `V3__link_order_items_to_menu.sql` | Adds the optional menu-item relationship to order items while preserving historical item-name and unit-price snapshots. |
| `V4__delivery_tracking_indexes.sql` | Adds indexes supporting rider delivery lookup, order event history, assigned-rider lookup, and rider location recency queries. |

The initial schema includes primary keys, foreign keys, uniqueness constraints, validation constraints, and indexes for the current domain model.

### 3. Authentication

Implemented endpoints:

- `POST /api/auth/register`
- `POST /api/auth/login`

Implemented security capabilities:

- Customer registration.
- Password hashing with BCrypt.
- Email normalization.
- Duplicate-email rejection.
- Password validation, including an 8–72 byte limit for BCrypt compatibility.
- JWT access-token issuance.
- JWT validation through Spring Security's OAuth2 Resource Server support.
- Role authorities for `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN`.
- Stateless security configuration.
- JSON responses for authentication and authorization failures.
- Method-level security enabled through `@EnableMethodSecurity`.

Access tokens currently have a configured lifetime of 15 minutes.

Refresh tokens, token revocation, and logout-based invalidation have not been implemented.

### 4. Menu-backed order creation

Implemented endpoint:

- `POST /api/orders`

The endpoint currently:

- Requires an authenticated customer.
- Requires a valid request body.
- Resolves the customer profile from the authenticated JWT subject.
- Validates the selected active restaurant.
- Validates requested menu item IDs against that restaurant.
- Rejects duplicate menu item IDs in one request.
- Rejects unavailable menu items.
- Rejects menu items belonging to another restaurant.
- Uses the menu item's persisted price rather than accepting a price from the client.
- Calculates line totals and the order total using `BigDecimal`.
- Stores item-name and unit-price snapshots on order items.
- Returns the created order representation.

A newly created order has the initial status `PLACED` and payment status `PENDING`. Payment confirmation and subsequent lifecycle transitions are implemented in the payment and order lifecycle modules.

### 5. Idempotent order creation

The order-creation API accepts the `Idempotency-Key` request header.

The implementation:

- Scopes an idempotency key to the customer.
- Stores a SHA-256 request hash.
- Returns the existing order when the same customer retries the same request with the same key.
- Rejects reuse of the same key with a different request payload.
- Uses a database uniqueness constraint on the customer and idempotency key.
- Handles concurrent insert conflicts by reloading the winning order after the failed writer transaction has rolled back.

Expected response behaviour:

| Scenario | HTTP response |
|---|---:|
| New order | `201 Created` |
| Retry with same key and same payload | `200 OK` |
| Same key with a different payload | `409 Conflict` |
| Unauthenticated request | `401 Unauthorized` |
| Authenticated restaurant or rider account | `403 Forbidden` |

### 6. Role restrictions

Order creation is protected by method-level authorization. Only a user with the `CUSTOMER` role can create an order through the current endpoint.

Integration tests verify the customer, restaurant, rider, and unauthenticated cases.

---

## Database

The current relational model includes the following tables:

| Table | Responsibility |
|---|---|
| `users` | Authentication identity, email, password hash, role, and enabled state. |
| `customers` | Customer profile linked to a user. |
| `restaurants` | Restaurant profile, ownership, location, and active state. |
| `riders` | Rider profile, capacity, load, online state, and last-seen timestamp. |
| `menu_items` | Restaurant menu items, prices, and availability. |
| `orders` | Order ownership, restaurant, status, payment status, total, idempotency key, and delivery coordinates. |
| `order_items` | Order item snapshots and optional menu-item reference. |
| `payments` | Payment record associated with an order. |
| `payment_events` | Processed payment event records. |
| `rider_locations` | Latest stored rider location. |
| `rider_offers` | Rider assignment offers and expiry state. |
| `deliveries` | Delivery assignment and delivery status. |
| `order_events` | Order event history. |
| `outbox_events` | Events intended for reliable asynchronous publication. |

The schema is backed by implemented workflows for payment processing, rider dispatch, delivery management, and transactional outbox publishing. AI support, evaluator tooling, and performance validation remain outstanding.

---

## API Endpoints

### Implemented

| Method | Endpoint | Purpose |
|---|---|---|
| `POST` | `/api/auth/register` | Register a customer and return an access token. |
| `POST` | `/api/auth/login` | Authenticate a customer and return an access token. |
| `POST` | `/api/orders` | Create an idempotent, menu-backed order. |
| `PATCH` | `/api/orders/{orderId}/status` | Restaurant advances an order through permitted acceptance and ready transitions. |
| `POST` | `/api/orders/{orderId}/cancel` | Customer cancels an eligible unpaid order. |
| `POST` | `/api/payments/webhook` | Verify and process signed payment-provider webhook events. |
| `POST` | `/api/riders/{riderId}/location` | Ingest authenticated rider location updates. |
| `PATCH` | `/api/riders/{riderId}/availability` | Set rider availability. |
| `GET` | `/api/riders/nearby` | Find nearby eligible riders (restaurant/admin access). |
| `GET` | `/api/riders/{riderId}/offers` | Retrieve outstanding rider offers. |
| `POST` | `/api/riders/{riderId}/offers/{offerId}/accept` | Accept a rider assignment offer. |
| `POST` | `/api/riders/{riderId}/offers/{offerId}/reject` | Reject a rider assignment offer. |
| `POST` | `/api/riders/{riderId}/deliveries/{deliveryId}/pickup` | Confirm pickup of an assigned delivery. |
| `POST` | `/api/riders/{riderId}/deliveries/{deliveryId}/complete` | Complete delivery and release reserved rider capacity exactly once. |
| `GET` | `/api/orders/{orderId}/track` | Stream customer-authorized tracking updates using Server-Sent Events (SSE). |

### Planned

| Method | Endpoint | Intended purpose |
|---|---|---|
| `GET` | `/api/orders/{id}` | Dedicated order detail endpoint, if not already exposed through the current order API. |
| `POST` | `/api/support/ask` | Answer customer support questions using actual order data. |
| `POST` | `/api/eval/actors` | Create test actors for evaluator scenarios, when enabled. |

OpenAPI documentation at `/docs` is still planned. Confirm the live controller mappings before treating this table as an external API contract; endpoint names and HTTP methods must match the implementation exactly.

---

## Authentication and Authorization

Authentication uses JWT bearer tokens.

Example request:

```http
Authorization: Bearer <access-token>
```

The token identifies the user through its subject claim and carries role authorities. The application is configured to validate tokens using the configured issuer and signing key.

The JWT signing secret must be supplied through environment configuration. Do not commit actual secrets, private keys, or local `.env` files.

---

## Order Creation and Idempotency

Example request:

```http
POST /api/orders
Authorization: Bearer <access-token>
Idempotency-Key: order-request-unique-key
Content-Type: application/json
```

```json
{
  "restaurantId": "RESTAURANT_UUID",
  "deliveryLatitude": 26.9124,
  "deliveryLongitude": 75.7873,
  "items": [
    {
      "menuItemId": "MENU_ITEM_UUID",
      "quantity": 2
    }
  ]
}
```

The request intentionally contains menu item IDs and quantities, not prices. The backend retrieves the menu item price from PostgreSQL and calculates the total.

For a retry, the client must send the same idempotency key and the same logical request. Reusing the key with a different payload is rejected.

---

## Payments, Dispatch, and Delivery

### Payment confirmation

`POST /api/payments/webhook` verifies the provider signature using HMAC-SHA256 over the timestamp and raw request body, enforces timestamp tolerance, validates the amount against the order total, and records provider event IDs for idempotent processing. Payment success updates payment state transactionally; the restaurant must still advance the order through the permitted lifecycle.

### Order lifecycle

The implemented order progression is:

```text
PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED
```

Restaurant transitions are ownership-checked and payment-gated. Customer cancellation is restricted to eligible unpaid orders. Lifecycle changes are persisted to `order_events`.

### Rider location, availability, and dispatch

- Rider location updates are authenticated, ownership-checked, timestamp-validated, and persisted in PostgreSQL.
- Redis GEO is used to find nearby riders in distance order; PostgreSQL is authoritative for online state, heartbeat freshness, and remaining capacity.
- Riders without a fresh heartbeat are treated as unavailable after 60 seconds.
- When an order becomes `READY`, an outbox event is published asynchronously through RabbitMQ.
- Dispatch offers are reserved transactionally, have a 30-second acceptance window, and exclude riders already offered the same order.
- Order and rider rows are locked during reservation to prevent duplicate assignment and capacity overflow.
- Expired or rejected offers release reserved capacity and allow dispatch to try another candidate.

### Delivery progression and capacity

An accepted offer creates an assigned delivery and reserves rider capacity. Pickup changes delivery and order state to `PICKED_UP` without releasing capacity. Completion changes both to `DELIVERED` and decrements rider load once. Repeated completion requests are idempotent and do not decrement capacity again.

## Live Tracking and ETA

`GET /api/orders/{orderId}/track` provides an SSE stream to the owning customer. Tracking updates include order status, assigned rider, latest rider coordinates, destination coordinates, distance estimate, ETA estimate, and location timestamp where available.

The current ETA is a simple Haversine straight-line distance estimate divided by a configurable average speed. It is not a road-route or traffic-aware ETA. The current emitter registry is in application memory and is suitable for a single application instance; multi-instance deployments need cross-instance event distribution (for example, Redis Pub/Sub) before claiming horizontally scaled live tracking.

## Testing and Verification

The latest reported full-suite result after Stage 4 is **107 tests**.

| Test environment | Tests run | Failures | Errors | Skipped | Result |
|---|---:|---:|---:|---:|---|
| H2 (`./mvnw clean test`) | 107 | 0 | 0 | 21 | BUILD SUCCESS |
| PostgreSQL 16.16 + Redis 7 + RabbitMQ 4 (`./mvnw -Dspring.profiles.active=postgres-test test`) | 107 | 0 | 0 | 0 | BUILD SUCCESS |

The Stage 4 delivery lifecycle integration suite contributes 16 tests covering pickup, completion, idempotency, concurrency, rollback when rider load is invalid, authorization, SSE tracking, location/ETA recalculation, and terminal stream closure.

### Verified areas

- Authentication, role restrictions, and menu-backed idempotent order creation.
- Signed payment webhook verification, timestamp tolerance, amount validation, and duplicate-event handling.
- Order lifecycle transitions and payment-gated acceptance.
- Rider location ingestion, freshness checks, availability, and Redis GEO lookup.
- Transactional outbox publication and RabbitMQ dispatch consumption.
- Nearest-first rider selection, offer expiry/rejection, reassignment, and concurrent reservation safety.
- Delivery pickup and completion, with exactly-once rider capacity release.
- Order event persistence and customer-authorized SSE tracking with ETA recalculation.

### Database verification

Flyway migrations V1 through V4 were reported successful in the PostgreSQL test database. A capacity invariant query found no riders with `current_load < 0` or `current_load > capacity` after the Stage 4 test run.

These are test-suite results, not a production load test. They do not establish that the application can sustain 50,000 orders per day. That target still requires workload simulation, profiling, and capacity testing.

---

## Local Development Setup

### Prerequisites

Install or provide:

- Java 21
- Docker Engine
- Docker Compose
- Git

Maven is included through the Maven Wrapper.

### 1. Clone the repository

```bash
git clone git@github.com:Sayan-deo/tomato-live.git
cd tomato-live
```

Use the repository URL configured for your GitHub account if it differs.

### 2. Create local environment configuration

Copy the example file:

```bash
cp .env.example .env
```

Generate a JWT signing secret:

```bash
openssl rand -base64 32
```

Place the generated value in `.env`. Keep this file local and do not commit it.

Example local configuration:

```dotenv
DB_URL=jdbc:postgresql://localhost:5433/tomato_live
DB_USERNAME=tomato
DB_PASSWORD=change_me
JWT_SECRET_BASE64=replace_with_generated_secret
```

Use credentials appropriate to your local PostgreSQL setup.

### 3. Start PostgreSQL

```bash
docker compose up -d
```

Check the container:

```bash
docker compose ps
```

The development database is configured on host port `5433`, mapped to PostgreSQL's container port `5432`.

### 4. Run the application

Export the variables from `.env` into your shell, or provide them directly:

```bash
set -a
source .env
set +a

./mvnw spring-boot:run
```

The application starts on:

```text
http://localhost:8080
```

### 5. Stop the application and database

Stop the Spring Boot process with `Ctrl+C`, then stop the database container:

```bash
docker compose down
```

This preserves the named PostgreSQL volume. Do not use `docker compose down -v` unless you intentionally want to delete the local database volume.

---

## Configuration

The application uses environment-backed configuration for database connection details and JWT signing material.

| Variable | Purpose |
|---|---|
| `DB_URL` | JDBC URL for PostgreSQL. |
| `DB_USERNAME` | PostgreSQL username. |
| `DB_PASSWORD` | PostgreSQL password. |
| `JWT_SECRET_BASE64` | Base64-encoded JWT signing secret. |

The repository should contain `.env.example` with placeholders. The actual `.env` file is local-only and ignored by Git.

The test profile uses a dedicated PostgreSQL database named `tomato_live_test` when the PostgreSQL test profile is selected. Keep test and development databases separate.

---

## Running Tests

### Default H2 test profile

```bash
./mvnw clean test
```

### PostgreSQL test profile

Ensure PostgreSQL is running and the dedicated test database exists. Configure the PostgreSQL test profile with the required database credentials and JWT secret, then run:

```bash
./mvnw -Dspring.profiles.active=postgres-test test
```

To run only order creation tests:

```bash
./mvnw -Dspring.profiles.active=postgres-test \
  -Dtest=OrderCreationIntegrationTest test
```

Do not point destructive or fixture-writing integration tests at a database containing data you need to preserve.

---

## Project Structure

The application uses domain-oriented packages under `com.tomato.live`.

```text
src/
├── main/
│   ├── java/com/tomato/live/
│   │   ├── auth/
│   │   ├── customer/
│   │   ├── delivery/
│   │   ├── dispatch/
│   │   ├── menu/
│   │   ├── order/
│   │   ├── payment/
│   │   ├── restaurant/
│   │   ├── rider/
│   │   ├── security/
│   │   ├── tracking/
│   │   ├── user/
│   │   └── TomatoLiveApplication.java
│   └── resources/
│       ├── application.properties
│       └── db/migration/
│           ├── V1__initial_schema.sql
│           ├── V2__add_menu_and_idempotency.sql
│           └── V3__link_order_items_to_menu.sql
└── test/
    ├── java/com/tomato/live/
    │   ├── auth/
    │   ├── order/
    │   └── TomatoLiveApplicationTests.java
    └── resources/
        └── application.properties
```

This is a representative view of the main domain packages and migration layout. Additional classes and repository files exist within those packages.

---

## Remaining Work

The core order-to-delivery backend (Stages 1–4) is implemented and has passed the reported H2 and PostgreSQL + Redis + RabbitMQ integration suites. Remaining project milestones are:

### 1. AI-assisted support

- Implement `POST /api/support/ask`.
- Retrieve current order state from backend services/database before answering.
- Never invent order status, rider location, or ETA.
- Add tests for missing orders, ownership, stale data, and unsupported questions.

### 2. Evaluator compatibility

- Implement `POST /api/eval/actors` behind an explicit environment flag.
- Verify exact request/response field names, authentication tokens, webhook signing format, status codes, and all evaluator-required routes.
- Run the evaluator contract scenarios end to end.

### 3. End-to-end and load testing

- Build the simulator for 200 orders and 100 moving riders.
- Exercise dispatch contention, offer timeouts, rider capacity, payment retries, and location updates.
- Measure throughput, latency, queue depth, database contention, and resource usage.
- Validate the 50,000-orders-per-day design target rather than assuming it from the technology choices.

### 4. Deployment and project documentation

- Add OpenAPI documentation at `/docs`.
- Document environment variables, startup dependencies, migrations, operational checks, and failure recovery.
- Prepare a reproducible deployment configuration and deployment guide.
- Review logging, metrics, health checks, secrets, rate limits, and multi-instance tracking distribution.

---

## Engineering Priorities

The implementation prioritizes:

1. Data correctness and transaction boundaries.
2. Authentication and authorization.
3. Idempotent API behaviour.
4. Database-enforced integrity.
5. Reliable asynchronous processing.
6. Concurrency safety for dispatch and rider capacity.
7. Observable and testable behaviour.

The target of 50,000 orders per day is a design requirement, not a measured performance claim. Load testing and capacity validation are required before claiming that the application meets that target.

---

## Current Status Summary

| Area | Status |
|---|---|
| Spring Boot and Java foundation | Implemented |
| PostgreSQL, Docker Compose, and Flyway V1–V4 | Implemented and tested |
| JWT authentication and role-based authorization | Implemented |
| Menu-backed order creation and idempotency | Implemented and tested |
| Signed payment webhook | Implemented and tested |
| Order lifecycle and cancellation rules | Implemented and tested |
| Rider location ingestion and availability | Implemented and tested |
| Redis GEO rider discovery | Implemented and tested |
| Transactional outbox and RabbitMQ dispatch | Implemented and tested |
| Rider offers, expiry, reassignment, and concurrency controls | Implemented and tested |
| Delivery pickup/completion and exactly-once capacity release | Implemented and tested |
| Customer SSE tracking and ETA estimate | Implemented and tested |
| AI-assisted support | Remaining |
| Evaluator actor endpoint and contract verification | Remaining |
| Load simulation and 50,000-orders/day validation | Remaining |
| OpenAPI, deployment, and final documentation | Remaining |

**Latest reported verification:** H2 107 tests (21 skipped, zero failures/errors); PostgreSQL 16.16 + Redis 7 + RabbitMQ 4: 107 tests (zero skipped, failures, or errors). These results reflect the developer-reported test runs and should be refreshed whenever the code changes.

---

## License

No license has been selected yet. Until a license is added to the repository, do not assume that others have permission to reuse, modify, or distribute this project.
