**English** | [简体中文](README.zh-CN.md)

# ContentionGuard

*Contention-Aware Transaction Scheduling and Correctness Verification for High-Concurrency OLTP Workloads*

![Java 21](https://img.shields.io/badge/Java-21-365e7c) ![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-336791) ![Maven 3.9.11](https://img.shields.io/badge/Maven-3.9.11-84405d) ![JUnit 5](https://img.shields.io/badge/JUnit-5-39754c)

## Overview

When twenty approvals compete for the last two seats, locking the course prevents over-enrollment. When one student's applications for overlapping courses reach approval together, the transactions lock different courses and must also coordinate access to the student's timetable. ContentionGuard uses university course selection to study how these two kinds of contention affect correctness and throughput.

Students apply for courses and administrators decide applications through independent Java CLI sessions. The benchmark calls the same business service as the HTTP server to compare four concurrency-control and scheduling baselines with two course-level micro-batch schedulers. Each experiment records what clients observed and checks those outcomes against the committed PostgreSQL state.

## Key Results

| What was measured | Recorded result |
|---|---|
| Application and acceptance | 14 business REST endpoints. All 39 official cases passed (26 Example Set, 13 Test Set). |
| Source-archive reproduction | 39/39 unit tests, 54/54 integration tests and 5/5 smoke checks on the `phase-8.1-complete` baseline. |
| Query workload | 500,000 background application records at LARGE scale. Six query families across three scales and four index configurations yielded 156 parameterized conditions and 1,680 measured execution plans (1,560 primary, 120 follow-up). |
| Selective index lookup | **128.4×** for the LARGE Q2 heavy-student application history. IDX0 and IDX1 returned the same 150 rows in median execution times of 93.347 and 0.727 ms. |
| Adversarial concurrency | 70 deterministic database runs matched their expected outcomes, including the anomalies expected from unprotected transactions. |
| OLTP experiments | Phase 6 replayed 198,000 main-matrix requests. Phase 7 replayed 297,000. All **216/216** Phase 7 formal and control runs passed verification (198 main, 12 hotspot migration, 6 capacity). |

**Hot-course approvals (W1), 32 workers, Zipf θ = 1.2.** Comparing medians of three independent runs per strategy, P1-Fixed improved write goodput by **20.81% over B4** and **10.70% over B1**. Against B4, its all-request P99 fell **16.49%** and physical write transaction attempts fell **29.60%**. All three strategies committed all 1,500 requests in each run. [Per-run results](experiments/phase7/results/benchmark-summary.csv) · [Query measurements by condition](experiments/phase4/results/query-summary.csv)

## System Architecture

```mermaid
flowchart LR
    cli["Student / Admin CLI"] -->|HTTP / JSON| http["Javalin server · B1"]
    http --> service["SelectionService"]
    driver["Benchmark driver"] --> service
    service --> tx["Transaction execution"]
    tx -->|JDBC / HikariCP| db[(PostgreSQL)]
    db -->|snapshot| verifier["Verifier"]
    driver -->|operation history| verifier
```

| Maven module | Responsibility |
|---|---|
| `common` | Shared request and response records, roles, decisions and application statuses. |
| `client` | Independent CLI JVM built on JDK HttpClient. Its dependencies contain no database driver. |
| `server` | Javalin routes, authentication, business rules, transaction execution and JDBC repositories. The production HTTP path uses B1. |
| `benchmark` | Generates data and request sequences, runs query experiments and drives the same write service through B1–B4, P1-Fixed and P1-Adaptive. |
| `verifier` | Independently inspects database snapshots and operation histories through JDBC, without depending on server internals. |
| `integration-tests` | Exercises real PostgreSQL schemas, Server and CLI processes, official workflows and experiment correctness gates. |

## Database Design & Correctness

Four BCNF relations separate identity (`users`), registration windows (`registration_periods`), offerings (`courses`) and application history (`course_applications`). Primary keys, foreign keys and row-level `CHECK` constraints enforce local rules. A partial unique index covers active student–course pairs. Enrollment counts and confirmed credits are derived from the applications. [Schema](database/schema/001_schema.sql) · [Invariant definitions](docs/INVARIANTS.md)

| Rule | Condition |
|---|---|
| I1 · Capacity | Confirmed enrollment fits within each course's capacity. Pending applications reserve no seats. |
| I2 · Timetable | A student's confirmed courses in the same period cannot overlap on the same day. Back-to-back classes are valid. |
| I3 · Credits | Confirmed credits in each period stay within the student's allowance. |
| I4 · Active uniqueness | Each student–course pair has at most one Pending or Confirmed application. |
| I5 · Registration window | Apply, approve, reject and drop require an active window with `start_at ≤ validation_time < end_at`. |
| I6 · State and audit | Applications start Pending. An admin can confirm or reject them. The owning student can drop a Confirmed application. Reapplication creates a new record and preserves the prior decision. |

B1 acquires resources in **Course → Student → Application** order, sorts peers by primary key and rereads state after locking. `InvariantChecker` checks the final snapshot, including stored timestamps and decision fields. `HistoryVerifier` reconciles per-application transitions and total counts with reported commits. Internal window checks and historical transitions are marked `NOT_VERIFIABLE` when the execution path supplies insufficient evidence.

## Concurrency Control Strategies

| Strategy | Mechanism |
|---|---|
| B1 | Deterministic pessimistic locking under READ COMMITTED. |
| B2 | Version-based optimistic concurrency control with course and student compare-and-swap checks and bounded retries. |
| B3 | PostgreSQL Serializable Snapshot Isolation with bounded whole-transaction retries. |
| B4 | Static per-course FIFO scheduling. Each write keeps its own B1 transaction. |
| P1-Fixed | Fixed-limit micro-batching. Queued writes for one course share a transaction. |
| P1-Adaptive | Contention-aware micro-batching. Each course's recent queue depth sets its batch limit. |

Phase 5 also runs B0 (unprotected READ COMMITTED) and B0-SI (unprotected REPEATABLE READ) to expose concurrency anomalies. The performance comparison covers the six strategies in the table. [Concurrency verification](docs/CONCURRENCY_VERIFICATION.md)

## Proposed Micro-Batch Scheduler

B4 pays for a database transaction per write even when several approvals for the same course are already queued. P1 can drain that FIFO into one READ COMMITTED transaction. One batch per course runs at a time. Other courses can run concurrently, reads use their ordinary path, and queued writes hold no connection.

1. Lock the course, then lock distinct students in ascending ID order. Reread the applications after the locks are held.
2. Execute each request in FIFO order with the shared business SQL and its own database clock check. Later approvals see seats taken or released earlier in the batch.
3. Return request results once the transaction outcome is known. Valid writes commit together even if another request was rejected. A batch containing only business rejections rolls back. An unexpected SQL failure also rolls back the whole batch. A lost commit acknowledgement is recorded as `UNKNOWN_COMMIT_OUTCOME`.

**P1-Fixed** drains up to **8** waiting requests. **P1-Adaptive** uses the **CAUTIOUS** policy with limits **1 / 2 / 4 / 8**. An exponentially weighted moving average (EWMA) of queue depth and hysteresis govern level changes. Both policies add **0 ms** of aggregation wait. The physical-attempt counts below show how many transactions each workload required. [Scheduler and pseudocode](docs/MICRO_BATCH_SCHEDULER.md)

![Physical write transaction attempts per run across W1–W4 at 32 workers](experiments/phase7/charts/05-physical-transactions.svg)

## Experimental Evaluation

The main comparison uses closed-loop workers, identical request sequences, the LARGE background dataset, IDX1 and a pool of 32 connections. Each W1 run below starts from the same data, processes 1,500 requests and verifies the final state. Each cell is a median of three runs. Write goodput counts committed logical writes per second. P99 covers every logical request through its final outcome, including queueing and retries. [Run-level medians and ranges](experiments/phase7/results/strategy-comparison.csv) · [Verification results](experiments/phase7/results/invariant-results.csv)

**W1 · 32 workers · Zipf θ = 1.2**

| Strategy | Write goodput/s | P99 (ms) | Successful writes | Physical write attempts |
|---|---:|---:|---:|---:|
| B1 | 1,084.77 | 94.02 | 1,500 | 1,500 |
| B2 | 1,239.51 | 58.15 | 1,158 | 3,312 |
| B3 | 578.58 | 60.38 | 847 | 4,614 |
| B4 | 993.93 | 103.62 | 1,500 | 1,500 |
| P1-Fixed | 1,200.80 | 86.53 | 1,500 | 1,056 |
| P1-Adaptive | 1,191.81 | 87.54 | 1,500 | 1,064 |

B2 achieved the highest median goodput here. It committed 1,158 of 1,500 writes with 3,312 physical attempts. B2 and B3 can exhaust their retry budgets under this level of contention. In W2, contention follows the student across courses and every P1 batch was a singleton. In W5, Adaptive classified the new hot course as HOT on its third dispatch in all three repeats. The Fixed and Adaptive goodput ranges overlapped.

![W1 committed writes per second as closed-loop worker count increases](experiments/phase7/charts/01-concurrency-goodput.svg)

<details>
<summary>Request P99, query speedups and hotspot migration</summary>

![W1 all-request P99 latency by worker count](experiments/phase7/charts/02-concurrency-p99.svg)

![LARGE query speedups relative to IDX0, by parameter case and index configuration](experiments/phase4/results/charts/speedup.svg)

![W5 goodput and mean batch size across the uniform and two hotspot epochs](experiments/phase7/charts/08-dynamic-hotspot.svg)

</details>

<a name="quick-start-for-tas"></a>

## Quick Start

The accepted source ran on **Windows 11 x64**, with a full **JDK 21**, native **PostgreSQL 16.16**, and both Windows PowerShell 5.1 and PowerShell 7. The Wrapper pins Maven 3.9.11. The first build needs access to Maven Central or a populated dependency cache. [Clean-room receipt](docs/REPRODUCIBILITY.md)

**1. Select the tools.** Open PowerShell in the repository root. If Java 21 and `psql` are already configured, begin with the version checks.

```powershell
$env:JAVA_HOME = Read-Host 'Full path to JDK 21'
$pgBin = Read-Host 'Full path to the PostgreSQL 16 bin directory'
$env:Path = "$env:JAVA_HOME\bin;$pgBin;$env:Path"
java --version
javac --version
psql --version
```

**2. Create the project database.** On a fresh instance, connect once as an authorized database administrator. Substitute the actual TCP port for 5432 if needed. Run the SQL and psql commands below at its prompt. The application uses the ordinary database owner. [Existing database and ownership checks](database/README.md)

```powershell
psql -X -h 127.0.0.1 -p 5432 -U postgres -d postgres -W
```

```text
CREATE ROLE contentionguard LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
\password contentionguard
CREATE DATABASE contentionguard OWNER contentionguard;
\q
```

**3. Configure and start.** Enter the ordinary role's password in the local `.env`. Match the database address, port, name and user. Keep `SERVER_PORT` and `CLIENT_BASE_URL` in sync. The scripts load this file and give process environment variables precedence.

```powershell
if (!(Test-Path -LiteralPath .env)) { Copy-Item .env.example .env }
notepad .env
```

Save the file before running the next block. **Demo initialization replaces the four project tables and their data in the configured database's public schema.** Use the dedicated project database.

```powershell
.\scripts\check-env.ps1
.\scripts\build.ps1
.\scripts\init-db.ps1 -Seed demo
.\scripts\start-server.ps1
.\scripts\start-client.ps1 ready
```

**4. Open two clients.** In two additional PowerShell terminals at the project root, select the same JDK and run this command once per terminal.

```powershell
.\scripts\start-client.ps1 shell
```

| Session | CLI login | Demo fixture password | Example |
|---|---|---|---|
| Student | `login zhen001` | `Zhen12345` | `apply C203` |
| Admin | `login jia001` | `Jia12345` | `admin applications C203 Pending`, then `admin approve A<number>` |

Enter passwords at the CLI prompt. Use the application ID printed in the student terminal for `A<number>`. Type `exit` in each client and stop the Server from the first terminal. [Demo walkthrough](docs/DEMO.md)

```powershell
.\scripts\stop-server.ps1
```

<a name="advanced-experiments"></a>

## Reproducing the Experiments

**Business acceptance.** With the project built and the managed Server stopped, run the following from the root. Integration and smoke checks need the Server running. The official suite builds its own executables and starts isolated Server and Client JVMs.

```powershell
.\scripts\test.ps1
.\scripts\start-server.ps1
try {
    .\scripts\test.ps1 -Integration
    if ($LASTEXITCODE) { throw 'Integration tests failed' }
    .\scripts\smoke.ps1
    if ($LASTEXITCODE) { throw 'Smoke test failed' }
} finally {
    .\scripts\stop-server.ps1
}
.\scripts\test-official.ps1 -Suite All
```

**Short experiment checks.** With the managed Server stopped, these four independent entries exercise query plans, the concurrency verifier, B1 and P1-Adaptive. Each creates its own experiment schema.

```powershell
.\scripts\run-query-benchmark.ps1 -Scale Small -Seed 42
.\scripts\run-verifier.ps1 -Repeats 1
.\scripts\run-oltp-benchmark.ps1 -Mode Single -Strategy B1 -Workload W1 -Workers 4 -Scale Small -Requests 80
.\scripts\run-oltp-benchmark.ps1 -Mode Single -Strategy P1-Adaptive -Workload W1 -Workers 4 -Scale Small -Requests 80
```

<details>
<summary>Full recorded protocols for Phases 4–7</summary>

Run these separately to reproduce the full query matrix, adversarial verification, OLTP baselines, six-strategy comparison, migration and capacity controls. Scripts print each new output directory. Seed 42 is the formal workload seed.

```powershell
.\scripts\run-query-benchmark.ps1 -Scale All -Seed 42
.\scripts\run-verifier.ps1 -Repeats 5
.\scripts\run-oltp-benchmark.ps1 -Mode Full -Repeats 3 -Seed 42
.\scripts\run-oltp-benchmark.ps1 -Mode Phase7 -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode DynamicHotspot -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode Capacity -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
```

</details>

## Repository Structure

```text
ContentionGuard/
├── common/
├── client/
├── server/
├── benchmark/
├── verifier/
├── integration-tests/
├── database/        (schema, seeds, queries, indexes)
├── experiments/     (phase4, phase5, phase6, phase7)
├── scripts/
├── docs/
├── .mvn/wrapper/
├── .env.example
├── mvnw / mvnw.cmd
├── README.md
├── README.zh-CN.md
└── pom.xml
```

## Documentation

| Document | Contents |
|---|---|
| [System design](docs/DESIGN.md) | API contracts, normalization and state transitions |
| [Invariants](docs/INVARIANTS.md) | I1–I6, enforcement and verification scope |
| [Query analysis](docs/QUERY_ANALYSIS.md) | Index configurations, query plans and selectivity |
| [Concurrency verification](docs/CONCURRENCY_VERIFICATION.md) | Deterministic schedules and observed SQLStates |
| [OLTP benchmark](docs/OLTP_BENCHMARK.md) | Workload generation, retry costs and frozen protocol |
| [Micro-batch evaluation](docs/MICRO_BATCH_SCHEDULER.md) | Policies, atomicity, ablation and hotspot migration |
| [Reproducibility](docs/REPRODUCIBILITY.md) | Tested environment, packaging and clean-room results |

## Limitations

The experiments use one PostgreSQL node and synthetic closed-loop workloads. A worker issues its next request after the previous one finishes, so queueing under a fixed external arrival rate remains unmeasured. Course-level batching helps when requests share a course. Student-level hotspots can leave little to batch, and one technical failure can affect every write in a batch.

Three runs per condition support a comparison of medians and ranges. They show no consistent performance advantage for Adaptive over Fixed. The verifier checks specific invariants and the history available in each run. A general proof of serializability would require a separate argument.

This standalone repository contains the project implementation, SQL fixtures, regression tests and experimental results. The original course handouts are available through the course. [Project and data provenance](docs/PROJECT_CONTEXT.md)
