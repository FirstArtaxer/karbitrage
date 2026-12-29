# Karbitrage

Karbitrage is a Kotlin/Ktor backend for finding spot arbitrage opportunities between Iranian exchanges and LBank. The backend is being built before the UI.

Current stage: official four-venue REST depth adapters and the decimal/PostgreSQL storage foundation. The profit engine, production ingestion, and operational deployment are later steps. The existing last-price API provides reference observations; executable arbitrage will use order books, fees, depth, inventory assumptions, and freshness.

## Launch scope

- Iranian exchanges: Nobitex, Wallex, Tabdeal.
- Foreign exchange: LBank only.
- Required coins: BTC, ETH, SOL, XRP, DOGE, TON, TRX, ADA, LTC, UNI, PUMP, LINK.
- Native TOMAN and USDT markets on the Iranian venues; USDT markets on LBank.
- Target coverage: 84 coin books plus three USDT/TOMAN conversion books. Each listing and asset identity must be verified; configured coverage is not proof of available liquidity.

The old last-price collectors and reflection discovery have been removed. The explicit depth registry contains Nobitex, Wallex, Tabdeal and LBank only. Automatic collection is stopped until the Day 4 ingestion lifecycle is implemented; reference-price endpoints serve existing stored observations. Offline fixture coverage does not certify live availability.

## Prerequisites

- JDK 17; the build pins the Java 17 toolchain.
- Use the checked-in Gradle wrapper.
- Docker for PostgreSQL integration tests.
- An empty PostgreSQL database for persistent operation.

## Build and tests

```sh
./gradlew test
./gradlew postgresTest
./gradlew build
```

`test` runs domain, offline exchange-fixture, H2 storage, and HTTP tests. `postgresTest` runs the same storage contract against a temporary PostgreSQL 16.11 container and requires a working Docker daemon. It fails instead of silently skipping when Docker is unavailable. CI runs both tasks.

The PostgreSQL checks cover fresh/repeated migrations, decimal and UTC timestamp round trips, unique snapshot provenance, cursor pagination, audit costs, retention of audit-referenced snapshots, and migration from the packaged runnable JAR.

## Local run

```sh
./gradlew run
```

With no environment selection, the server uses an in-memory H2 database and logs that data is ephemeral. It listens on port 8080. Tests use an isolated in-memory database and do not start live collectors.

For PostgreSQL, supply the existing environment-based configuration:

```sh
export ENV=prod
export DATABASE_URL=jdbc:postgresql://localhost:5432/karbitrage
export DATABASE_DRIVER=org.postgresql.Driver
export DATABASE_USER=karbitrage
# Set DATABASE_PASSWORD through your local secret-management mechanism.
./gradlew run
```

## Database and domain contract

The project has no production data to upgrade. Start with an empty database/schema. Flyway applies `V1__market_storage.sql` before services start; there is no automatic baseline, CSV import, or legacy upgrade path. An existing prototype database must be replaced with a fresh development database explicitly. The application does not delete it automatically.

A HikariCP pool bounds the application to five connections by default, with acquisition, validation, network, and statement deadlines. The pool closes when the application stops. Runtime constructors no longer create or alter tables through Exposed SchemaUtils.

The schema stores:

- Immutable configuration versions and market definitions, including units, precision rules, and explicit taker fees.
- Normalized snapshots and ordered bid/ask levels with source references and unique provenance.
- Opportunity transitions linked to their input snapshots and configuration, with exact cost breakdowns.
- Normalized last-price batches and individual observations for the reference-price API.

New domain amounts use exact decimal strings and `NUMERIC(38,18)`: at most 20 integer digits and 18 fractional digits. Oversized values fail validation rather than round silently. Source IRR prices convert to TOMAN by dividing by ten; USDT is a distinct currency. Endpoint units must be configured explicitly. SQL timestamps use UTC `TIMESTAMP WITH TIME ZONE` with PostgreSQL microsecond precision.

Order books require positive prices/quantities, two nonempty sorted sides, no crossed/locked best prices, and at most 200 levels per side. Blocking repository calls belong on `Dispatchers.IO`. `MarketRepository` provides bounded cursor history and explicit retention batches; referenced snapshots stay available while their audit transitions are retained. Automatic scheduling belongs to the ingestion lifecycle work.

The existing reference-price DTO still uses `Double` because its adapters do. Those values cannot recover source precision and must not feed the future arbitrage calculator. The new domain/storage path accepts source decimal strings directly.

Migration files become immutable after release. Add a new version for subsequent schema changes; do not edit an applied migration or enable Flyway clean in the application.

To apply migrations without starting HTTP or exchange collection:

```sh
java -Denv=prod -cp build/libs/karbitrage-all.jar com.artaxer.persistence.DatabaseSetupMainKt
```

This uses the same `DATABASE_*` environment variables as the server.

## Coverage probe

```sh
./gradlew -q coverageProbe --args="--json build/coverage.json"
./gradlew -q coverageProbe --args="--coin UNI --venue Tabdeal"
```

The probe reads public metadata/depth and emits JSON plus a terminal summary. `--no-depth` checks metadata only. Empty/one-sided depth, transport errors, and halted/offline markets create gaps. The process exits unsuccessfully when selected markets have gaps. Run connectivity validation from the actual deployment location as well as locally.

The current probe checks the 84 coin-market entries. The three conversion-book checks and source-unit/asset certification remain explicit launch gates.

## HTTP API

- `GET /health`: process liveness, independent of the database.
- `GET /ready`: database availability.
- `GET /symbols`, `GET /exchanges`: twelve launch symbols and the explicit four-venue allowlist.
- `GET /cryptos/last-prices`: latest reference observations.
- `GET /cryptos/prices?symbol=BTC&from=2026-12-28T00:00&to=2026-12-29T00:00&limit=100`: bounded history.
- `GET /cryptos/prices/live?symbol=BTC`: existing reference-price stream.

History timestamps are interpreted as UTC. Ranges must be ordered and no longer than 31 days. `limit` defaults to 100 and must be 1–500. Results are ordered by descending ingestion ID. When another page exists, `X-Next-Cursor` supplies the exclusive `before` value for the next request. Symbol matching is exact and case-insensitive. `withMargins=true|false` controls reference-price comparisons within the returned page; these do not include execution costs.

## Deployment status

The checked-in Docker/Compose files remain development examples. TLS, secrets, restricted networking, observability, off-host backups, and deployment/rollback drills are required before a VPS production release. Live order placement and withdrawals are outside the current detector scope.
