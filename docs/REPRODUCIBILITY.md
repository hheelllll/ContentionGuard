# Reproducibility

Open PowerShell in a checkout of this repository or in the extracted source directory. The [Quick Start](../README.md#quick-start-for-tas) covers JDK 21, a native PostgreSQL 16 database owned by an ordinary role, a new local `.env`, the Maven Wrapper, two CLI sessions and official acceptance. The default database schema for the Demo is `public`. The integration suite requires the managed Server to be up. Stop it before the official suite rebuilds the executables.

For a short experiment check, run the four commands under [Advanced experiments](../README.md#advanced-experiments). They use isolated schemas and clean them on normal exit. Each benchmark writes new results. The larger published experiments and their settings are indexed in [Experiment evidence](EXPERIMENTS.md).

The archive is built from the selected Git tree with `scripts/package-source.ps1`. It includes all six modules and tests, the script-only Maven Wrapper and its hidden properties file, database SQL, PowerShell entry points, technical documentation, summary CSVs, representative plans and figures. The tracked portfolio contains the project-authored source and data. Local configuration, raw experiment logs and build outputs stay outside the source archive.

## Verified on Windows

The following results and timings were measured from the original Phase 8.1 checkout and its source ZIP. The portfolio retains the same Java, SQL, Maven build and test implementation.

Both runs used Windows 11 x64 (build 26200), native PostgreSQL 16.16, pgJDBC 42.7.8 and Maven 3.9.11, pinned by the Wrapper. The checkout used PowerShell 7.6.9 and JBR 21.0.9. The extracted project used Windows PowerShell 5.1 and a standard Microsoft OpenJDK 21.0.13.1. An ordinary database owner ran the application and tests. The clean database used SCRAM authentication on a separate loopback port.

| Check | Checkout | Extracted source |
|---|---:|---:|
| Reactor modules built | 6/6 | 6/6 |
| Unit / integration tests | 39/39, 54/54 | 39/39, 54/54 |
| Official Example / Test Set cases | 26/26, 13/13 | 26/26, 13/13 |
| Smoke probes | 5/5 | 5/5 |
| Phase 5 scheduled outcomes | 70/70 | 14/14 (one repeat) |
| Phase 7 batch correctness gate | 27/27 | 27/27 |

The extracted source built with Git absent from PATH. The Maven distribution and third-party dependencies came from a cache. A separate PostgreSQL instance, database role, project directory with spaces and new local configuration isolated the run. Two live CLI processes logged in, submitted C203, approved its generated ID and read the committed enrollment. The Server and HikariCP both logged their shutdown. The small Phase 4 run measured 52 query scenarios. Single-condition B1 and P1-Adaptive each committed 80 of 80 requests and passed the snapshot and history checks.

The runtime uses prepared SQL and the HTTP routes enforce role and ownership checks. The reviewed B1 transaction path commits before publishing success and rolls back failures. The client dependency rule, executable JAR contents and verifier dependency tree confirm the module boundaries. Source changes made for packaging cover scripts, configuration examples, delivery rules and documentation. The frozen Java, POM and SQL files match the Phase 7 baseline.

The experiment audit checked the 500,000-application background, original request and configuration fingerprints, run-level medians, invariant results and chart inputs. The Q2 LARGE heavy-student query returned 150 rows and sped up 128.40x with IDX1. Phase 6 has 198,000 main requests and Phase 7 has 297,000. All 216 Phase 7 formal and control runs passed verification. At W1, 32 workers, theta 1.2, Fixed raised median goodput by 10.70% versus B1 and 20.81% versus B4. Its median physical write attempts fell from 1,500 to 1,056. W2 produced singleton batches. The three W5 repeats show adaptation after hotspot migration, with overlapping Fixed and Adaptive performance. [Query plans](QUERY_ANALYSIS.md) and [micro-batch results](MICRO_BATCH_SCHEDULER.md) give the condition-specific measurements.

These checks cover one Windows host. Other PostgreSQL 16 patch releases and downloading every Maven dependency into an empty cache remain untested. Use `.\scripts\package-source.ps1 -Revision HEAD` to package this portfolio and print that archive's SHA-256. The historical receipt below identifies the Phase 8.1 source ZIP used for these measurements.

<!-- detached-receipt -->

## Acceptance receipt, 2026-11-30

**Original Phase 8.1 source candidate.** `ContentionGuard-Source-Candidate.zip` contains 241 files under `ContentionGuard/`, 595,722 bytes. SHA-256 is `07a4a4e56297e3a060e64eeebf25aaeb086ab928e476dbb79e7eb367e99ba3bb`. The adjacent `ContentionGuard-Source-Candidate.manifest.txt` lists every member and its SHA-256. The archive contains the guide and verified results preceding this receipt. This receipt is detached so it can identify the exact archive that was tested. The repository and the companion report carry the full text.

### Observed exits and wall-clock times

Cells give process exit code / seconds. An empty cell denotes a step assigned to the other run. The original checkout and the extracted ZIP ran the official suite independently. The Example count is 22 sequential cases plus four edge cases. The Test Set count is seven student plus six admin cases.

| Operation | Original checkout | Final ZIP |
|---|---:|---:|
| Environment and SQL probe | 0 / 3.88 | 0 / 2.22 |
| Six-module Maven build | 0 / 13.59 | 0 / 13.22 |
| 39 unit tests | 0 / 6.55 | 0 / 6.77 |
| Initialize official Example | | 0 / 0.34 |
| Initialize official Demo | | 0 / 0.34 |
| Start managed Server | 0 / 0.84 | 0 / 0.84 |
| Two CLI logins, submit, approve and read back | | 0 / 0.96 |
| 54 integration tests | 0 / 173.24 | 0 / 169.07 |
| Five smoke probes | 0 / 1.48 | 0 / 1.60 |
| Graceful Server stop | 0 / 0.57 | 0 / 0.53 |
| 39 official cases | 0 / 48.10 | 0 / 52.78 |
| Restore development Demo | 0 / 0.50 | |
| Phase 4 SMALL query experiment | | 0 / 15.13 |
| Phase 5 verifier (five / one repeats) | 0 / 32.00 | 0 / 15.50 |
| Phase 6 single B1 run | | 0 / 19.97 |
| Phase 7 single Adaptive run | | 0 / 22.76 |

The extracted source started with zero public tables, no target directories and a fresh configuration. The final run used PostgreSQL on loopback port 52477, HTTP on port 52478 and database `cg_ta_database` owned by `cg_ta_role`. The role had no superuser, role-creation or database-creation privilege. Both clients exited 0. The student created Pending A502 for C203, the admin approved it in the other JVM, and the student read it as Confirmed. The two managed Server logs recorded Javalin stopped and HikariCP shutdown completed.

The small query run loaded 10,000 applications and collected 520 primary measurements across 52 scenarios, plus 30 follow-up measurements. The single-condition OLTP checks covered the 36 baseline and 27 batch correctness cases. Each completed all 80 write requests. The snapshot, conservation, effects, I5 history and I6 history checks all passed. Phase 5 also executed 40 real HTTP operations in both environments, with zero HTTP 500 responses and zero observed deadlocks. The HTTP path exposes limited internal history, as described in the Phase 5 report.

### Source, experiments and package checks

- Verified the client Enforcer rule and inspected the client and verifier executable JARs. Audited connection ownership, parameter binding, conditional writes, rollback and shutdown in the shared production path.
- Fixed the experiment runner's dependency on Git metadata and newer .NET hash functions. Relative experiment output now resolves from the project directory. Tool detection checks for `javac`, and JAR discovery uses a literal directory. From an archive, runs record `source-archive` and a normalized source SHA-256. Both runs reported the independently computed digest `45173daccf957c2de4dc633bf4d8d0e8651d1d0f79ed6aff840f68e8ff222957`. The dataset and workload fingerprints also matched.
- The checkout's only retained machine-specific documentation path records the original PostgreSQL installation in the Phase 0 report. Git archive membership, CRCs, the blob inventory, Markdown file links and all 241 extracted files were checked. The single root includes 12 representative JSON plans, 13 text plans and 20 SVGs. The Wrapper uses its tracked shell launchers and `.mvn/wrapper/maven-wrapper.properties`.
- The verified source archive excluded the three instructor PDFs. Its inventory also excluded `.env`, version-control metadata, IDE settings, `.run`, build outputs, database files, backups, raw logs and videos. Scans of the reachable Git blobs, ZIP entries and 180 local log, measurement and test-report files found no matching database credentials. All 124 local Markdown file links in the ZIP resolved. Public Demo account passwords belong to the official seeds.
- Recomputed the Q2 medians (93.347 / 0.727 ms). Checked Phase 6's 44 x 3 and Phase 7's 66 x 3 main runs, plus Phase 7's 12 migration and six capacity runs. All 20 charts regenerated from CSV matched the published SVGs after newline normalization. In the specified W1 condition, P1-Fixed reduced median P99 by 7.96% versus B1 and 16.49% versus B4. In W5 the new hotspot reached HOT on dispatch three in all three repeats (15.84-16.46 ms). WAL bytes were not measured.
- The original Demo was restored with today's open window, five seed applications, A501 Pending and confirmed counts 2/0/0/2 for C201-C204. The owned temporary clusters and their roles were removed after the extracted runs. The development PostgreSQL service remained running.

Two external validation-launcher issues were observed. PowerShell 5.1 initially treated a normal psql NOTICE as fatal in the evidence logger. A later preflight supplied an empty environment override for the clean role password. Both launchers were corrected, and the complete sequence passed from the unmodified extracted source. Classpaths, Maven inputs, data and captured log paths were checked. This was a single-host run with a third-party Maven cache, without a kernel file-access trace.

The digest above identifies the original course archive. The repository's [README](../README.md) provides the current Quick Start and four short experiment commands.
