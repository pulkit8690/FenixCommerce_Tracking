# Design

## Architecture

```mermaid
flowchart LR
  CSV[CSV file] --> IMP[CsvImporter<br/>validate, normalise, dedup]
  IMP -->|input_rows, shipments, jobs| DB[(SQLite WAL)]
  subgraph Worker process
    POOL[WorkerPool<br/>N threads] --> CLAIM[JobClaimer<br/>atomic lease + fairness]
    CLAIM --> DB
    POOL --> PROC[FetchProcessor]
    PROC --> GATE[CarrierGate<br/>Semaphore + token bucket<br/>shared by all threads]
    GATE --> CLIENT[UspsClient / Fixture / Fake server]
    CLIENT --> PARSER[UspsPageParser<br/>pure]
    PARSER --> PROC
    PROC -->|one transaction| DB
    PROC --> SCHED[NextCheckCalculator<br/>pure]
  end
  DB --> CLI[show / totals / list / reconcile]
  PAUSE[carrier_state.paused_until] <--> DB
  CLAIM -. excludes paused carriers .-> PAUSE
```

Layering: `cli` -> `worker`/`ingest` -> `usps`/`schedule`/`store`; `schedule` and `UspsPageParser` are **pure** (no I/O, injected `Clock`/zone) which is why they are exhaustively unit-tested.

## Data model
`input_rows` (every CSV row with its outcome) · `shipments` (state + `next_check_at` + `schedule_reason`) · `scan_events` (idempotent history) · `fetches` (every attempt: outcome, http status, `due_at`, `started_at`) · `jobs` (durable queue, one row per shipment) · `carrier_state` (shared pause) · `import_batches`, `schema_version`. Versioned SQL in `src/main/resources/db/migration`, applied at startup inside a write transaction (safe for concurrent starters).

Time handling: instants are stored as UTC text `yyyy-MM-ddTHH:mm:ss.SSSZ` (fixed width, so SQL comparisons are correct). Retrieval time (`scan_events.first_seen_at`, `fetches.started_at`) is always kept apart from the carrier's scan wall-clock (`event_date_raw`, `event_time_raw`, `scan_local_date/datetime`). `scan_timezone` is NULL and `scan_tz_status = UNKNOWN` because USPS shows local times without a zone; nothing ambiguous is ever converted to UTC.

## Dedup / event identity
`event_key = SHA-256(lower(collapse(description)) | date raw | time raw | location raw)`, `UNIQUE(shipment_id, event_key)`, `INSERT OR IGNORE`.
- A repeated page changes nothing (0 new events).
- A late-reported scan with a timestamp **older** than the newest stored scan is still new, because no comparison with "the latest" is ever made.
- Two identical scans (same wording/time/place) on one page are treated as one event (documented trade-off; USPS repeats a summary of the latest scan on the page).
- A bad fetch (parse error, NO_HISTORY, network failure) never deletes or rewrites stored scans.

## Scheduling state machine
```mermaid
stateDiagram-v2
  [*] --> Active: import (due now)
  Active --> Active: fetch OK -> next = f(status, expected date, scans)
  Active --> Retry: transient failure (backoff, Retry-After)
  Retry --> Active: fetch OK
  Active --> Paused: 403/captcha (carrier paused, jobs kept)
  Paused --> Active: cool-down over
  Active --> Terminal: status DELIVERED
  Terminal --> [*]: next_check_at = NULL, job DONE, never re-queued
```
`NextCheckCalculator.compute` is the single decision function (see ASSUMPTIONS.md for the table, DST handling and the stale-OFD rule). It runs inside the same transaction that stores the result, so `shipments.next_check_at`, `schedule_reason` and `jobs.due_at` always agree (`reconcile` checks this).

## Queue and leases
One `jobs` row per shipment (`UNIQUE(shipment_id)` = at most one active job). Claim:

```sql
BEGIN IMMEDIATE;
UPDATE jobs SET state='LEASED', lease_owner=?, lease_expires_at=?, claimed_at=?, attempts=attempts+1
 WHERE id = (SELECT id FROM jobs
             WHERE (state='PENDING' AND due_at<=?) OR (state='LEASED' AND lease_expires_at<?)
             ORDER BY priority, due_at LIMIT 1)
RETURNING *;
COMMIT;
```
Single statement, single short write transaction: two threads or processes cannot claim the same job; an expired lease (crashed worker) is claimable by anyone. Results are applied in one transaction guarded by `lease_owner`, so a worker that lost its lease cannot apply a stale result and a re-run never duplicates scans (events are idempotent). Lease > job deadline, validated at startup.

**Fairness:** priority 0 (delivery day/OFD) first, but after `worker.priority_burst` consecutive priority-0 claims the next claim prefers a due priority-1 job: six-hour work gets >= 1/(burst+1) of claims under contention and cannot starve (tested).

## Rate limiting and concurrency
`CarrierGate` (one per carrier, shared by all threads): fair `Semaphore` (max in-flight) + thread-safe token bucket (`rate_per_second`, `burst`). Permits are released in `finally`. A job that cannot obtain permits within the job deadline is released unchanged. Requests have connect + request timeouts and a hard deadline; a timeout is recorded as `TIMEOUT` and retried with backoff, freeing the worker.

## Failure handling
| event | handling |
|---|---|
| 5xx / IO / timeout | record fetch, `consecutive_failures++`, retry at min(backoff, normal next check); Retry-After honoured |
| 429 | as above using Retry-After; carrier paused for min(Retry-After, cool-down) |
| 403 / captcha / "access denied" | `carrier_state.paused_until = now + cool-down` (persisted, all threads and processes stop); job returned to PENDING; loud log |
| page structure unrecognised | `PARSE_ERROR`: scans untouched, redacted HTML copy in `logs/parse-failures/`, backoff retry |
| no history / label created / not found | `NO_HISTORY`: success, prior data kept, normal schedule |
| worker crash | lease expires, another worker re-claims; reprocessing is idempotent |
| after `worker.max_consecutive_failures` | job `FAILED`, visible in `list --failed` / `reconcile` |

## Trade-offs
- **SQLite:** zero setup for reviewers, transactional, `RETURNING` for atomic claims. Single writer: write transactions are kept tiny (claim = 1 statement; apply = 1 transaction per fetch) and the HTTP fetch is *outside* any transaction. Throughput ceiling is DB-write bound rather than HTTP bound at high thread counts (see LOADTEST.md).
- **Lease-based queue in the DB** instead of an in-memory queue: survives restarts/crashes and keeps "what is due" and "what is scheduled" in one place. Cost: polling (1 s default) instead of push.
- **Per-process fairness counter:** simple and testable; with several worker processes each applies the ratio independently.
- **Fixtures are synthetic** because live access is unconfirmed; the parser is selector-driven with text fallbacks so a real saved page needs only selector tweaks.

## What would change for Postgres / multi-node
- Claim with `SELECT ... FOR UPDATE SKIP LOCKED` (row-level locks, many concurrent claimers, no global write lock); `lease_expires_at` kept for crash recovery.
- Per-carrier limits must be **cluster-wide**: Redis token bucket (Lua script / `INCR`+TTL window) and a Redis/DB semaphore with TTL for in-flight counts; `carrier_state` pause already lives in the shared DB.
- Use `timestamptz`, partial indexes (`WHERE state='PENDING'`), a connection pool (HikariCP) and a proper migration tool (Flyway); move the fairness counter to the DB or use aging.
- Optional: LISTEN/NOTIFY or a queue (SQS/Kafka) to replace polling; separate fetcher and parser tiers.
