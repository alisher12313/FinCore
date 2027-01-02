# FinCore

A banking microservices system built with Java, Spring Boot, and modern cloud-native technologies. FinCore simulates a real-world fintech backend with multi-currency transfers, event-driven notifications, OAuth2 security, and full observability.

---

## Architecture

```
                        ┌─────────────────────────────┐
                        │         API Gateway          │
                        │    Spring Cloud Gateway      │
                        │         Port 8085            │
                        │    JWT Validation (Keycloak) │
                        └──────────────┬───────────────┘
                                       │
                    ┌──────────────────┼──────────────────┐
                    │                  │                   │
          ┌─────────▼──────┐  ┌────────▼───────┐         │
          │ Account Service│  │Transaction Svc │         │
          │   Port 8080    │  │   Port 8082    │         │
          │   PostgreSQL   │  │   PostgreSQL   │         │
          │   Redis Cache  │  │   MongoDB      │         │
          │   Keycloak JWT │  │   Redis (rate  │         │
          └────────┬───────┘  │    limiting +  │         │
                   │          │   idempotency) │         │
                   │          └────────┬───────┘         │
                   │                   │                  │
                   └──────────┬────────┘                  │
                              │ Kafka                     │
                              │ (account.status.changed)  │
                              │ (transfer.completed)      │
                              ▼                           │
                   ┌──────────────────┐                   │
                   │Notification Svc  │◄──────────────────┘
                   │   Port 8084      │
                   │   MongoDB        │
                   │   Email (SMTP)   │
                   └──────────────────┘
```

---

## Services

| Service | Port | Description | Database |
|---|---|---|---|
| API Gateway | 8085 | Central entry point, JWT validation, routing | — |
| Account Service | 8080 | Account management, multi-currency, caching | PostgreSQL + Redis |
| Transaction Service | 8082 | Transfers, idempotency, rate limiting, audit logs | PostgreSQL + MongoDB + Redis |
| Notification Service | 8084 | Kafka consumer, email notifications | MongoDB |

---

## Tech Stack

| Category | Technologies |
|---|---|
| Languages | Java 21, SQL |
| Backend | Spring Boot 4.x, Spring Data JPA, Spring Security, Spring Cloud Gateway |
| Messaging | Apache Kafka (2 topics, 3 event types) |
| Caching & Rate Limiting | Redis (idempotency TTL 24h, rate limiting 5 req/min) |
| Databases | PostgreSQL (2 instances), MongoDB (2 instances) |
| Security | Keycloak, OAuth2, JWT (Authorization Code + PKCE, Client Credentials) |
| Service Communication | OpenFeign (Client Credentials M2M) |
| DevOps | Docker, Docker Compose, Liquibase migrations |
| Libraries | MapStruct, Lombok, Hibernate/JPA, Bean Validation, JavaMailSender |

---

## Key Features

- **Multi-currency transfers** — real-time exchange rate conversion via external currency API (KZT, USD, EUR)
- **Idempotent transfers** — per-user idempotency keys claimed atomically in Redis (`SET NX`) before any money moves, with the PostgreSQL unique constraint as the durable fallback
- **Rate limiting** — Redis-based fixed-window counter (5 transfers/min per user, keyed on the JWT subject)
- **Concurrency-safe balances** — pessimistic row locks (`SELECT ... FOR UPDATE`) acquired in a fixed order to prevent double spending and deadlocks
- **Event-driven notifications** — Kafka async pipeline with dead-letter topic recovery and email delivery through SMTP (a local Mailpit inbox by default, or Gmail)
- **Dual-database architecture** — PostgreSQL for transactional data, MongoDB for immutable audit logs and notifications
- **OAuth2 security** — Keycloak Authorization Code + PKCE for users, Client Credentials for service-to-service calls
- **Response caching** — Redis `@Cacheable` on account profile reads with `@CacheEvict` on mutations
- **Dynamic filtering** — JPA Specifications for paginated transfer history with status, amount, and date filters

---

## Performance

Load tested with k6 through the gateway: 100 users sending requests without pauses for 60 seconds (70% profile reads, 15% transfer history, 10% transfers, 5% top-ups).

| Metric | Before | Now |
|---|---|---|
| Requests per second | 13 | **1,141** |
| Errors | 22.6% | **0%** |
| Average response time | 7.7 s | **87 ms** |
| P95 response time | 30.2 s | **185 ms** |
| P99 response time | 30.7 s | **264 ms** |

At a steady 500 requests per second, P95 is 16 ms.

The first load test showed that parallel transfers blocked each other while waiting for database connections. [Design Decisions](#design-decisions) explains the cause and the fix.

"Now" is the middle of three runs after warm-up, and "Before" is one run of the earlier code. Both ran on a 4-core, 15 GB cloud VM together with the databases, Kafka, Keycloak and k6, with the four services running outside Docker. With everything in Docker, the middle of three runs was 1,276 requests per second with a P95 of 194 ms and no errors. After every run, the balances added up and no transfer was left unfinished. All transfers used one currency, so the exchange-rate API was not part of the test. To run it yourself, see [load-test](load-test/README.md).

---

## Event Flow

```
POST /transfers
    │
    ├── Rate limit check (5/min per user)
    ├── Idempotency: return stored result if key already processed
    ├── Claim key in Redis (SET NX), insert PENDING row → PostgreSQL
    ├── Feign → Account Service /internal/transfer (locks rows, debit/credit)
    ├── Update transfer → DONE (or FAILED)
    ├── Save audit log → MongoDB
    └── Publish transfer.completed → Kafka
                                          │
                              Notification Service
                                  ├── Save notification → MongoDB
                                  └── Send email → Mailpit (default) or Gmail
```

---

## Getting Started

### Run with Docker Compose

You only need Docker with Docker Compose.

```bash
git clone https://github.com/alisher12313/FinCore.git
cd FinCore
docker compose up --build
```

The first start takes a few minutes because it builds the services. There is nothing to configure: Keycloak loads its realm, clients, roles and demo users from [`keycloak/fincore-realm.json`](keycloak/fincore-realm.json).

### Try it

Run the demo in a second terminal (on Windows, use Git Bash):

```bash
./demo.sh
```

Alice and Bob log in and open accounts, and Alice sends Bob 250 KZT. The script repeats the same request to show that it isn't paid twice, then waits for the email.

| What | Address | Login |
|---|---|---|
| API Gateway | `http://localhost:8085` | access token |
| Emails (Mailpit) | `http://localhost:8025` | — |
| Keycloak admin | `http://localhost:9090` | `admin` / `admin` |

The demo users are `alice` and `bob` (role `user`) and `manager` (role `admin`, can freeze accounts). Each password is the same as the username. To call the API yourself, get a token first:

```bash
TOKEN=$(curl -s http://localhost:9090/realms/fincore/protocol/openid-connect/token \
  -d grant_type=password -d client_id=demo-client -d username=alice -d password=alice \
  | grep -o '"access_token":"[^"]*"' | cut -d'"' -f4)
curl http://localhost:8085/account/my -H "Authorization: Bearer $TOKEN"
```

`demo-client` accepts a username and password only to keep the demo short. Real users log in or register in the browser through `gateway-client` (Authorization Code + PKCE).

### Settings

Everything has a default. To use your own passwords, a currency API key or a Gmail account, copy `.env.example` to `.env` and edit it before the first start. Transfers between different currencies need `CURRENCY_API_KEY`.

The databases and Keycloak keep what they were first started with. If you ran an older version of FinCore, or change passwords later, start again with empty data (**this deletes all local accounts and transfers**):

```bash
docker compose down -v
```

### Run the services from your IDE

This and the tests need Java 21 and Maven 3.9+. Start only the databases, Kafka, Keycloak and Mailpit, then run the four applications. Their default settings match these containers.

```bash
docker compose up -d postgres-account postgres-transaction mongo-transaction mongodb-notification redis-account redis-transaction kafka keycloak mailpit
```

---

## API Endpoints

### Account Service (`/account`)

| Method | Path | Auth | Description |
|---|---|---|---|
| POST | `/account` | user | Create account |
| GET | `/account/my` | user | Get own profile |
| POST | `/account/my/balance` | user | Top up balance |
| GET | `/account/my/balance/convert` | user | Convert balance to another currency |
| PATCH | `/account/{id}/freeze` | admin | Freeze account |
| PATCH | `/account/{id}/unfreeze` | admin | Unfreeze account |

### Transaction Service (`/transfer`)

| Method | Path | Auth | Description |
|---|---|---|---|
| POST | `/transfer` | user | Create transfer |
| GET | `/transfer/{id}` | user | Get transfer by ID |
| GET | `/transfer/history` | user | Paginated transfer history with filters |

### Query Parameters for `/transfer/history`

```
?page=0&size=10&status=DONE&minAmount=100&createdAfter=2025-01-01T00:00:00
```

---

## Database Schema

### PostgreSQL — Account Service
```
accounts: id, user_id, account_number, balance, currency, status, email, created_at
```

### PostgreSQL — Transaction Service
```
transfers: id, idempotency_key, from_account_id, to_account_id, amount, currency, status, initiated_by, created_at
```

### MongoDB — Transaction Service
```
audit_logs: _id, transferId, eventType, fromAccountId, toAccountId, amount, initiatedBy, timestamp
```

### MongoDB — Notification Service
```
notifications: _id, userId, type, message, sentAt, status
```

### Redis Keys
```
idempotency:{userId}:{key} → transferId (or IN_PROGRESS)  TTL 24h (5min while in progress)
rate:{userId}:{window}     → request counter               TTL 1min
accounts             → cached account DTO   TTL 10min
```

---

## Design Decisions

**Why MongoDB for audit logs?**
Audit logs are append-only and never updated — MongoDB's document model is a natural fit. Keeping them separate from transactional PostgreSQL data also means audit history survives even if the operational DB is migrated or reset.

**Why Kafka for notifications?**
Notifications are non-critical to the transfer flow — if email delivery fails, the transfer should still succeed. Kafka decouples the two concerns and provides at-least-once delivery guarantees with dead-letter topic recovery for failed events.

**Why idempotency key in both Redis and PostgreSQL?**
Redis is the fast path and the lock: `SET NX` claims the key atomically, so two concurrent requests with the same key cannot both move money. PostgreSQL is the source of truth — a PENDING row is inserted before the transfer, and the unique constraint on `idempotency_key` catches duplicates even if Redis was cleared. Keys are scoped per user so one user can never read another user's transfer through a reused key.

**Why pessimistic locking for balances?**
Transfers read a balance, check it, and write it back. Without a lock, two concurrent transfers can both pass the check and overspend. Rows are locked with `SELECT ... FOR UPDATE`, always in account-number order, so opposite transfers (A→B and B→A) cannot deadlock. This is covered by a Testcontainers test that fires 20 concurrent transfers at one account.

**Why is there no `@Transactional` on `TransferService`?**
A transfer calls Account Service over HTTP in the middle of its work. It used to run with `@Transactional(propagation = NOT_SUPPORTED)`, which means "no transaction" but still kept a database connection during that call. Saving the transfer then needed a second connection, so ten parallel transfers took all ten and waited for each other until they timed out. Now each query takes a connection only while it runs, and `open-in-view` is off for the same reason. A Testcontainers test runs 20 parallel transfers on a pool of 5 connections.

**Why separate Redis instances per service?**
Each service owns its own cache/rate-limit data. Shared Redis would create implicit coupling between services and make independent scaling harder.

**Why Client Credentials for Feign?**
Service-to-service calls (Transaction → Account) should not carry the user's JWT — a service should prove its own identity. Client Credentials gives Transaction Service its own token scoped to the `service` role, which Account Service validates independently.

---

## Testing

```bash
cd account-service && mvn test -Dtest='AccountServiceTest,AccountServiceIntegrationTest'
cd transaction-service && mvn test -Dtest='TransferServiceTest,TransferServiceIntegrationTest,TransferCompletedEventTypeTest'
cd notification-service && mvn test -Dtest='TransferCompletedEventTypeTest'
```

- `AccountServiceTest`, `TransferServiceTest` — unit tests (Mockito): transfers, freeze/unfreeze, idempotency, failure handling
- `AccountServiceIntegrationTest` — real PostgreSQL via Testcontainers (needs Docker): concurrent transfers never overspend, opposite transfers don't deadlock
- `TransferServiceIntegrationTest` — real PostgreSQL via Testcontainers (needs Docker): more parallel transfers than database connections all complete
- `TransferCompletedEventTypeTest` — in both services: the producer and the consumer agree on the Kafka event type

---

## Known Limitations

- **Cross-service consistency** — the debit/credit (Account Service) and the transfer record (Transaction Service) live in different databases. If Transaction Service crashes after the Feign call, the transfer stays PENDING and needs reconciliation. A production system would use a Saga or a transactional outbox.
- **Audit log and Kafka event are best-effort** — written after the transfer commits; failures are logged, not retried. A transactional outbox would guarantee delivery.
- **Exchange rates are fetched inside the balance transaction**, so locks are held during an external HTTP call.
- **The setup is for development only** — Keycloak runs in development mode over HTTP, and the realm file contains demo users with known passwords.

---

## Project Structure

```
FinCore/
├── account-service/          # Account management, caching
├── transaction-service/      # Transfers, Kafka producer, Redis
├── notification-service/     # Kafka consumer, email
├── fincore-gateway/          # API Gateway, JWT validation
├── keycloak/                 # Realm with clients, roles and demo users
├── load-test/                # k6 load test
├── demo.sh                   # Shows a transfer from login to email
├── docker-compose.yaml       # Full infrastructure + services
└── pom.xml                   # Parent POM
```

---

## Author

**Alisher Abden**
- GitHub: [@alisher12313](https://github.com/alisher12313)
- Email: abdenalisher@gmail.com
- LinkedIn: [linkedin.com/in/alisher12313](https://linkedin.com/in/alisher12313)