# Delivery-aware USPS tracking agent

A background worker that answers "Where is my order?" from a **stored shipment history**. It checks a shipment more often as delivery approaches and **stops once delivery is confirmed**. Built for the FenixCommerce engineering-intern project (`FenixCommerce_Tech_Interview_Tracking_Project.pdf`).

- Java 21, single fat jar (`target/tracker.jar`), picocli CLI, jsoup parser, SQLite (WAL) storage, JDK `HttpClient`.
- USPS end to end; other carriers are reported as *unsupported* so every input row is accounted for.
- Adaptive schedule (6 h / start of delivery day / 30 min / stop on Delivered), durable lease-based queue, parallel fetching with per-carrier in-flight and rate caps, crash recovery, access-denial pause.
- Deterministic demo, fake USPS server, and a 5,000-shipment load test with a kill-and-recover chaos run.

> **Privacy:** real tracking numbers are never committed, logged in full or shown in demos. `input/`, `fixtures-raw/`, `data/`, `*.db`, `logs/`, `loadtest-output/` and `target/` are git-ignored. Logs and tables mask numbers (`9400**************0001`); only `show` prints a full number (local use).
> All fixtures and the sample CSV are **synthetic**.

## Prerequisites
JDK 21 (`java -version`). Maven is **not** required: use the wrapper (`mvnw` / `mvnw.cmd`).

## Build and test
```powershell
.\mvnw.cmd clean verify          # compiles, runs all tests, builds target\tracker.jar
```
```bash
./mvnw clean verify
```
Tests are deterministic: fake clock, local fake HTTP servers, no live network.

## Quick start (about one minute, no network)
PowerShell (use `scripts\tracker.ps1`, or `java -jar target\tracker.jar` directly):
```powershell
.\mvnw.cmd -q -DskipTests package
New-Item -ItemType Directory -Force fx | Out-Null
Copy-Item src\test\resources\fixtures\in_transit_expected.html fx\default.html
java -jar target\tracker.jar import sample-data\sample.csv          # 125 rows -> tracked/duplicate/unsupported/invalid
java -jar target\tracker.jar worker --once --fixture-dir fx --threads 4   # fetch everything that is due, from saved pages
java -jar target\tracker.jar show 9400100000000000000004            # history, last success, next check
java -jar target\tracker.jar totals
java -jar target\tracker.jar reconcile
```
bash:
```bash
./mvnw -q -DskipTests package
mkdir -p fx && cp src/test/resources/fixtures/in_transit_expected.html fx/default.html
./scripts/tracker.sh import sample-data/sample.csv
./scripts/tracker.sh worker --once --fixture-dir fx --threads 4
./scripts/tracker.sh show 9400100000000000000004
./scripts/tracker.sh totals && ./scripts/tracker.sh reconcile
```
(`fx/` is just a scratch folder; `default.html` is served for every number unless `<number>.html` exists.)

## Commands
Global options (before the command): `--config <file>`, `--db <file>`, `--set key=value` (repeatable), `--now <ISO instant>` (fixed clock), `-v`, `-q`.

| command | purpose | example |
|---|---|---|
| `import <csv>` | import a batch (idempotent), print totals | `tracker import sample-data/sample.csv` |
| `worker` | run the thread pool; `--once` drains what is due and exits | `tracker worker --threads 8`<br>`tracker worker --once --fixture-dir fx`<br>`tracker worker --base-url http://127.0.0.1:8099/go/TrackConfirmAction` |
| `show <number>` | one shipment: status, expected date, **every scan**, last successful check, **next check (UTC + destination local)**, schedule reason | `tracker show 9400100000000000000001 --fetches` (`--json`) |
| `totals` | tracked / duplicate / unsupported / invalid (+ shipments by status) | `tracker totals --all` (`--batch N`, `--json`) |
| `list` | shipments, masked; filters `--status`, `--due`, `--failed`, `--terminal` | `tracker list --status OUT_FOR_DELIVERY` |
| `reconcile` | input rows vs shipments vs jobs, duplicate-scan checks; PASS/FAIL, exit 1 on failure | `tracker reconcile` |
| `demo` | deterministic PDF scenario with self-checks | `tracker demo` |
| `fake-server` | local fake USPS (delay, concurrency stats, error injection) | `tracker fake-server --port 8099 --delay 200ms --error-503 0.1` |
| `loadtest` | 5,000 numbers, 1 vs 16 threads; `--chaos`, `--all` | `tracker loadtest --all` |
| `config` | print effective configuration | `tracker config` |

Wrappers: `scripts/tracker.ps1`, `scripts/tracker.sh` (build the jar on first use).

### CSV format
Header row required; case-insensitive aliases: tracking = `tracking_number | tracking | trackingnumber | tracking_no | ...`, carrier = `carrier | carrier_name | ...`, time zone = `timezone | tz | destination_timezone | ...` (IANA ids such as `America/Chicago`). Tracking numbers are read as strings (leading zeros kept; `9.4001E+21` is rejected as spreadsheet-mangled). Details: [docs/ASSUMPTIONS.md](docs/ASSUMPTIONS.md).

### Live USPS use
**Verification status: BLOCKED (2026-12-13).** Low-rate authorized test-label checks to `https://tools.usps.com/go/TrackConfirmAction` returned HTTP 403 with an empty `text/html` response and multiple HTTP 200 non-tracking pages, including an Akamai challenge script. The client recognizes the captured challenge signature as `ACCESS_DENIED`; other unrecognised 200 pages remain safe `PARSE_ERROR` responses, so valid stored shipment data is preserved and never overwritten. No CAPTCHA or access-control bypass was attempted, and no tracking response was parsed or persisted. `worker` without `--fixture-dir/--base-url` calls this public results page politely (rate/in-flight caps, honest User-Agent).

To re-check with a number you own or are authorized to use, set `USPS_TRACKING_NUMBER` locally and run the opt-in test (it is disabled in normal builds):
```powershell
$env:USPS_TRACKING_NUMBER = "your-authorized-number"
.\mvnw.cmd -DrunLiveUspsTest=true -Dtest=LiveUspsIntegrationTest test
```
Add `-DcaptureLiveUspsResponse=true` only when you need to save the raw response to git-ignored `fixtures-raw/usps-live-response.html`. The test aborts, rather than passes, on any blocked or unrecognised response. Use `Redactor` before deriving any reusable fixture. Tests and demos otherwise use redacted/synthetic pages.

## The schedule (PDF table)
| situation | next check | `schedule_reason` |
|---|---|---|
| Delivered | none; scan saved, job done, never re-queued | `TERMINAL` |
| expected date is today (destination zone) or a *current* Out for Delivery scan | now + 30 min | `EXPECTED_TODAY_30_MIN`, `OFD_30_MIN` |
| active, date unknown or in the future | min(now + 6 h, 00:00 local of the expected day) | `SIX_HOUR`, `START_OF_DELIVERY_DAY` |
| rescheduled, no longer OFD | recomputed from the revised date | (as above) |
| expected date passed, no current OFD | six-hour checks again | `SIX_HOUR_EXPECTED_PASSED` |

Missing time zone falls back to `America/New_York` (shown as `FALLBACK`); an OFD scan is stale when it is not from today, is superseded by a later scan, or is older than 14 h. Full reasoning in [docs/ASSUMPTIONS.md](docs/ASSUMPTIONS.md).

## Configuration
`config/application.properties` (documented inline), overridable by env `TRACKER_<KEY_WITH_UNDERSCORES>` (e.g. `TRACKER_WORKER_THREADS=16`) and `--set key=value`. Durations: `6h`, `30m`, `20s`, `500ms` or ISO (`PT6H`).

| key | default | meaning |
|---|---|---|
| `db.path` | `data/tracker.db` | SQLite file |
| `schedule.six_hour_interval` / `thirty_min_interval` | `6h` / `30m` | cadences (use `2m` / `20s` for demos) |
| `schedule.ofd_max_age` | `14h` | OFD scan older than this is stale |
| `schedule.fallback_timezone` | `America/New_York` | when the CSV zone is missing/invalid |
| `retry.base` / `retry.max` / `retry.jitter` | `1m` / `1h` / `0.2` | exponential backoff for failures (never later than the normal check; Retry-After honoured) |
| `worker.threads` | `4` | worker threads (`--threads`) |
| `worker.lease_duration` | `2m` | crash-recovery lease (must exceed job deadline) |
| `worker.job_deadline` | `45s` | overall per-job time bound |
| `worker.poll_interval` | `1s` | idle poll |
| `worker.priority_burst` | `4` | fairness: max consecutive delivery-day claims before one six-hour claim |
| `carrier.usps.max_in_flight` | `8` | per-carrier simultaneous requests, all threads |
| `carrier.usps.rate_per_second` / `burst` | `10` / `1` | per-carrier token bucket |
| `carrier.usps.pause` | `30m` | cool-down after access denial |
| `usps.base_url`, `connect_timeout`, `request_timeout`, `user_agent` | see file | HTTP client |

## Demo
`tracker demo` replays the PDF scenario deterministically (fake clock, temp DB) and prints `show` at every step with `[OK]` self-checks. A real-time variant (seconds-scale intervals, watch the worker live) is in [docs/DEMO.md](docs/DEMO.md).

## Load test
`tracker loadtest --all` (5,000 synthetic numbers, 1 vs 16 threads, chaos kill/recover). Results, machine and limits: [docs/LOADTEST.md](docs/LOADTEST.md).

## Project structure
```
src/main/java/com/fenix/tracker
  cli/        picocli commands (Root, import, worker, show, totals, list, reconcile, demo, fake-server, loadtest)
  config/     AppConfig (defaults < file < env < --set)
  ingest/     CsvImporter, TotalsService
  carrier/    Carrier, TrackingNumberValidator, CarrierClient, FixtureCarrierClient
  usps/       UspsClient, UspsPageParser, StatusMapper, RetryAfter, Redactor
  domain/     Shipment, ParsedScan, TrackingSnapshot, Status
  store/      Db (WAL, tx), Migrator, ShipmentRepo, EventRepo, JobRepo, CarrierStateRepo, Reconciler
  schedule/   NextCheckCalculator, StaleOfdPolicy, RetryPolicy, TimezoneResolver
  worker/     WorkerPool, JobClaimer, FetchProcessor, CarrierGate, RateLimiter
  fake/       FakeUspsServer, SyntheticPages, ReplayClient
  loadtest/   LoadTestRunner, ReportWriter
src/main/resources/db/migration/V1__init.sql
src/test/resources/fixtures/*.html   redacted/synthetic USPS pages
docs/  DESIGN.md  ASSUMPTIONS.md  DEMO.md  LOADTEST.md  REQUIREMENTS.md
```
More: [docs/DESIGN.md](docs/DESIGN.md) (architecture, trade-offs), [docs/REQUIREMENTS.md](docs/REQUIREMENTS.md) (PDF traceability table).

