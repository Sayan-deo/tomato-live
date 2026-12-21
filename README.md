# Tomato Live

**A real-time food delivery backend focused on reliable order creation, payment processing, and intelligent rider dispatch.**

Tomato Live is a Java-based backend project designed around the operational requirements of a single-city food delivery platform handling a target volume of **50,000 orders per day**. Its core objective is to support reliable order processing and, as the platform develops, assign the nearest available rider when an order is ready while preventing duplicate assignments and rider-capacity violations.

> **Project status:** Foundation, authentication, database migrations, menu-backed order creation, idempotency, and role-restriction tests are implemented. Payment confirmation, order lifecycle enforcement, rider dispatch, and live tracking remain planned implementation milestones. This README distinguishes completed functionality from planned functionality.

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

Three Flyway migrations have been applied successfully:

| Migration | Description |
|---|---|
| `V1__initial_schema.sql` | Initial relational schema for users, customers, restaurants, riders, orders, order items, payments, payment events, rider locations, rider offers, deliveries, order events, and outbox events. |
| `V2__add_menu_and_idempotency.sql` | Adds menu items, an order request hash, and an idempotency lookup index. |
| `V3__link_order_items_to_menu.sql` | Adds the optional menu-item relationship to order items while preserving historical item-name and unit-price snapshots. |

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

A newly created order currently has the initial status `PLACED` and payment status `PENDING`. Payment confirmation and subsequent lifecycle transitions are not yet implemented.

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

The presence of a table in the schema does not mean its corresponding application workflow is complete. Payment processing, rider dispatch, delivery management, and outbox publishing remain future implementation work.

---

## API Endpoints

### Implemented

| Method | Endpoint | Purpose |
|---|---|---|
| `POST` | `/api/auth/register` | Register a customer and return an access token. |
| `POST` | `/api/auth/login` | Authenticate a customer and return an access token. |
| `POST` | `/api/orders` | Create an idempotent, menu-backed order. |

### Planned

The following endpoints are part of the target API contract and have not yet been completed:

| Method | Endpoint | Intended purpose |
|---|---|---|
| `POST` | `/api/orders/{id}/status` | Update order status through validated lifecycle transitions. |
| `POST` | `/api/riders/{id}/location` | Ingest rider location updates. |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | Accept a rider assignment offer. |
| `GET` | `/api/riders/{id}/offers` | Retrieve outstanding rider offers. |
| `GET` | `/api/orders/{id}` | Retrieve order details. |
| `GET` | `/api/orders/{id}/track` | Stream live order tracking updates using SSE or a documented WebSocket API. |
| `POST` | `/api/payments/webhook` | Verify and process payment-provider webhook events. |
| `POST` | `/api/support/ask` | Answer customer support questions using actual order data. |
| `POST` | `/api/eval/actors` | Create test actors for evaluator scenarios, when enabled. |

OpenAPI documentation at `/docs` is also planned.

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

## Testing and Verification

The project currently has **15 integration and application tests**.

The verified test breakdown is:

| Test class | Tests |
|---|---:|
| `OrderPersistenceIntegrationTest` | 1 |
| `OrderCreationIntegrationTest` | 9 |
| `TomatoLiveApplicationTests` | 1 |
| `AuthIntegrationTest` | 4 |
| **Total** | **15** |

### Verified scenarios

- Customer registration returns a JWT.
- Duplicate email registration is rejected.
- Valid login succeeds.
- Invalid login credentials are rejected.
- Order persistence and relationships work.
- Order creation uses the database menu price.
- Repeating a request with the same idempotency key returns the original order.
- Reusing an idempotency key with a different payload is rejected.
- Unavailable menu items are rejected.
- Menu items belonging to another restaurant are rejected.
- Unauthenticated order creation is rejected.
- Restaurant accounts cannot create customer orders.
- Rider accounts cannot create customer orders.
- Concurrent requests with the same idempotency key result in one persisted order and the same returned order ID.

### Database verification

The full suite has passed against:

- H2 using the default test profile.
- PostgreSQL 16.16 using a dedicated `tomato_live_test` database.

The PostgreSQL concurrency test exercised the unique constraint on `(customer_id, idempotency_key)`. One concurrent insert encountered SQLSTATE `23505`; the service recovered the already-created order. The test confirmed that only one order was persisted.

Most recently reported result:

```text
Tests run: 15, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

This result applies to the implemented scope. It does not verify the planned payment, dispatch, or tracking workflows.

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
./mvnw -Dspring.profiles.active=postgres-test clean test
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
│   │   ├── config/
│   │   ├── customer/
│   │   ├── menu/
│   │   ├── order/
│   │   ├── restaurant/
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

## Planned Work

The remaining work is organized around correctness before additional infrastructure or optimization.

### 1. Payment confirmation

- Implement `POST /api/payments/webhook`.
- Verify HMAC-SHA256 signatures against the raw request body.
- Validate webhook timestamps.
- Validate payment amount against the stored order total.
- Process each provider event ID at most once.
- Update payment and order records transactionally.
- Test valid signatures, invalid signatures, duplicate events, stale timestamps, and amount mismatches.

### 2. Order lifecycle

Implement and enforce:

```text
PLACED
  -> ACCEPTED
  -> READY
  -> PICKED_UP
  -> DELIVERED
```

Add cancellation rules and reject invalid transitions. An order must not be accepted or dispatched before payment succeeds.

### 3. Rider location and availability

- Implement rider location ingestion.
- Store and query recent rider locations efficiently.
- Treat riders with no location update for 60 seconds as offline.
- Evaluate Redis GEO or an equivalent location-query approach.

### 4. Asynchronous dispatch

- Publish dispatch work when an order becomes ready.
- Use an outbox-backed event flow or another reliable asynchronous mechanism.
- Find the nearest eligible rider within the configured radius.
- Offer an order to a rider with a 30-second acceptance window.
- Retry with another eligible rider when an offer expires.
- Enforce one active assignment per order.
- Enforce rider capacity under concurrent dispatch attempts.

### 5. Live tracking and ETA

- Implement an SSE or WebSocket tracking endpoint.
- Stream rider location updates to customers.
- Calculate and refresh estimated arrival times.

### 6. AI-assisted support

- Implement `/api/support/ask`.
- Answer order-status and delay questions using actual order records.
- Use backend tool calls to retrieve order data.
- Do not invent order status or delivery estimates.
- Classify delay reasons for operational analysis.

### 7. Evaluation and operational hardening

- Add the evaluator actor endpoint behind an environment flag.
- Publish OpenAPI documentation at `/docs`.
- Add dispatch race-condition integration tests.
- Build a simulator for 200 orders and 100 moving riders.
- Add deployment and operational documentation.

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
| PostgreSQL and Docker Compose | Implemented |
| Flyway migrations | Implemented |
| JWT authentication | Implemented |
| Role-based authorization | Implemented and tested for order creation |
| Menu-backed order creation | Implemented |
| Idempotency and concurrent order creation | Implemented and tested on PostgreSQL |
| Payment webhook | Planned |
| Order lifecycle enforcement | Planned |
| Rider location ingestion | Planned |
| Asynchronous rider dispatch | Planned |
| Live tracking and ETA | Planned |
| AI-assisted support | Planned |
| OpenAPI documentation | Planned |

---

## License

No license has been selected yet. Until a license is added to the repository, do not assume that others have permission to reuse, modify, or distribute this project.
