# Requirement traceability

Every sentence/requirement of `FenixCommerce_Tech_Interview_Tracking_Project.pdf` -> where it is implemented -> what proves it.
Test classes are in `src/test/java/com/fenix/tracker/`. "Demo" = `tracker demo` (also asserted by `DemoTest`); "Load" = `docs/LOADTEST.md`.

## Page 1: project, input and scope
| # | PDF requirement | Implemented in | Proof |
|---|---|---|---|
| P1 | Background worker answering "Where is my order?" from stored shipment history; check more often when delivery is expected, stop once confirmed | `worker/WorkerPool`, `FetchProcessor`, `store/*`, `schedule/NextCheckCalculator`, `cli/ShowCmd` | `WorkerFlowTest.deliveredIsTerminal...`, Demo steps 2-7 |
| P2 | CSV of 100+ numbers across carriers with carrier names and destination time zones where available | `ingest/CsvImporter` (alias headers, optional columns), `sample-data/sample.csv` (125 rows, synthetic) | `CsvImporterTest.sampleCsvIsFullyAccountedFor`, `headerAliasesAndBomAreAccepted` |
| P3 | Read tracking numbers as strings | `CsvImporter` (commons-csv, never numeric), `TrackingNumberValidator.normalize`, sci-notation rejection | `CsvImporterTest.leadingZerosArePreservedAsStrings`, `everyRowIsAccountedFor...` (row 8) |
| P4 | Process each unique carrier and number once | `CsvImporter` dedup on (carrier, number) + `UNIQUE(carrier,tracking_number)`; file-hash idempotency | `CsvImporterTest.everyRowIsAccountedFor...`, `reimportingSameFileIsIdempotent...`, `Reconciler` checks |
| P5 | Implement USPS end to end | `usps/*`, `worker/*`, `schedule/*` | `WorkerFlowTest`, `CliTest`, Demo |
| P6 | Other carriers: report number and carrier as unsupported so every input is accounted for | `CsvImporter` -> `input_rows.outcome=UNSUPPORTED`; `TotalsService`; `reconcile` "every input row has exactly one outcome" | `CsvImporterTest.everyRowIsAccountedFor...`, `CliTest`, Demo step 8 |
| P7 | Choose your own language and storage | Java 21 + SQLite (WAL) | `docs/DESIGN.md` |

## What to build
| # | PDF requirement | Implemented in | Proof |
|---|---|---|---|
| B1.1 | Scraper for the public USPS tracking results page | `usps/UspsClient` (URL `tools.usps.com/go/TrackConfirmAction?tLabels=`), `UspsPageParser` | `UspsClientTest`, `UspsPageParserTest` (live access unconfirmed - see ASSUMPTIONS) |
| B1.2 | Extract current status | `UspsPageParser.extractStatus`, `StatusMapper` | `UspsPageParserTest` (in_transit, OFD, delivered, attempted, pickup, RTS...) |
| B1.3 | Extract expected delivery date when shown | `UspsPageParser.extractExpected` (expected/scheduled/rescheduled/delayed, missing year, absent) | `UspsPageParserTest.inTransitWithExpectedDate`, `rescheduledHasRevisedDate`, `delayed`, `missingExpectedDateStaysNull`, `expectedDateWithoutYearUsesNearestYear` |
| B1.4 | Extract every visible scan, incl. hidden/"see all" history | `UspsPageParser.extractScans` (all `.tb-step`), in-page dedup | `UspsPageParserTest.manyScansIncludesHiddenSectionAndDedupsSummaryCopy` |
| B1.5 | Per scan keep carrier wording, date and time, location when available | `ParsedScan`, `scan_events.description_raw/event_date_raw/event_time_raw/location_raw` | `UspsPageParserTest.inTransitWithExpectedDate`, `missingTimeAndLocationPreservedAsNull` |
| B1.6 | Keep retrieval time separate from scan time | `scan_events.first_seen_at` (UTC retrieval) vs raw/local scan columns | `WorkerFlowTest.repeatedPageAddsZero...` (asserts `first_seen_at`), `show` output |
| B1.7 | Preserve missing values and ambiguous time zones | NULLs kept; `scan_timezone` NULL + `scan_tz_status=UNKNOWN`; never converted to UTC | `UspsPageParserTest.missingTimeAndLocationPreservedAsNull`, `WorkerFlowTest.repeatedPageAddsZero...` |
| B2.1 | Save events across runs; repeated page adds zero events | `EventRepo.insertAll` (`INSERT OR IGNORE`, `UNIQUE(shipment_id,event_key)`) | `WorkerFlowTest.repeatedPageAddsZeroEvents...`, Demo step 4 |
| B2.2 | A newly reported scan appears even when its timestamp is older than the latest stored | event identity ignores timestamps ordering | `WorkerFlowTest.repeatedPageAddsZeroEventsAndLateOlderScanIsInserted`, `UspsPageParserTest.latePair...` |
| B3.1 | Schedule each shipment independently using the table | `schedule/NextCheckCalculator`, per-shipment `next_check_at` + job | `ScheduleTest` (every table row) |
| B3.2 | Persist the next check; restart resumes the schedule | `shipments.next_check_at`, `jobs.due_at`, `WorkerPool.ensureJobs` | `WorkerFlowTest.restartResumesFromPersistedNextCheck`, Demo step 5 |
| B3.3 | Intervals configurable so reviewers can demo in minutes | `config/application.properties`, `config/demo.properties`, `--set` | `ScheduleTest.configurableIntervalsForDemo`, `Phase1Test.configPrecedenceDefaultsFileEnvOverride`, DEMO.md |
| B4.1 | Handle a missing tracking history | `UspsPageParser` -> `NO_HISTORY`; `FetchProcessor.applySuccess` keeps prior data | `UspsPageParserTest.labelCreatedNoHistory...`, `notFound...`; `WorkerFlowTest.noHistoryIsNotAnError...`, `freshShipmentWithLabelCreated...` |
| B4.2 | Handle changed page layout without losing prior scans | `PARSE_ERROR` path: scans untouched, redacted copy to `logs/parse-failures`, backoff | `UspsPageParserTest.changedLayoutIsParseError...`, `WorkerFlowTest.parseErrorKeepsPriorScansAndBacksOff` |
| B4.3 | Handle temporary network failures without losing prior scans | `RetryPolicy`, `FetchProcessor.applyFailure` | `WorkerFlowTest.timeoutIsRecorded...`, `ScheduleTest.backoff...`, `retryNeverLaterThanNormalCheck...`; Load chaos run |
| B4.4 | Bound concurrency | `CarrierGate` (Semaphore), `WorkerPool` thread count | `QueueConcurrencyTest.inFlightCapIsNeverExceeded...`, `parallelWorkersProcess...` |
| B4.5 | Honor retry delays | `UspsClient` Retry-After (seconds and HTTP-date), `RetryPolicy` | `UspsClientTest.rateLimitedHonoursRetryAfter...`, `retryAfterParsing`; `WorkerFlowTest.rateLimitedHonoursRetryAfter...`, `ScheduleTest.retryNeverLater...` |
| B4.6 | Pause on access denial | `carrier_state.paused_until`, `JobClaimer` excludes paused carriers, jobs kept | `WorkerFlowTest.accessDeniedPausesCarrier...`, `UspsClientTest.accessDeniedBy403AndByCaptchaBody` |
| B4.7 | Keep supplied tracking numbers out of public repos and demos | `.gitignore`, `Mask`, all fixtures/sample synthetic, `show` is the only full-number print | `CliTest` (output masked), `UspsClientTest.redactorRemoves...`; final grep recorded in PROGRESS.md |
| B4.8 | Use redacted saved pages for repeatable tests and the demo | `src/test/resources/fixtures/*.html`, `SyntheticPages`, `FixtureCarrierClient`, `ReplayClient` | `UspsPageParserTest`, `DemoTest` |

## Schedule table
| # | PDF row | Implemented in | Proof |
|---|---|---|---|
| S1 | Active, date unknown or in the future -> in six hours, or at the start of the expected **local** delivery day if sooner | `NextCheckCalculator` (rule 3, `atStartOfDay(zone)`) | `ScheduleTest.row1_*`, `dstSpringForwardDay`, `dstFallBackDay`, `midnightThatDoesNotExist...`, `sameInstantDifferentZones...` (Honolulu, Anchorage, LA, NY) |
| S2 | Expected date today, or status -> Out for Delivery -> every 30 minutes | rule 2 + `StaleOfdPolicy` | `ScheduleTest.row2_*`, Demo step 3 |
| S3 | Delivery rescheduled and no longer OFD -> recalculate using the revised date | revised date stored then rules 2/3 | `ScheduleTest.row3_rescheduledRecalculatesFromRevisedDate`, `UspsPageParserTest.rescheduledHasRevisedDate` |
| S4 | Expected date passed and no current OFD -> resume six-hour checks | rule 5 (`SIX_HOUR_EXPECTED_PASSED`) | `ScheduleTest.row4_*`, `staleOfd_*` |
| S5 | Delivered -> save the final scan and stop polling | terminal handling in `FetchProcessor` | `ScheduleTest.row5_*`, `WorkerFlowTest.deliveredIsTerminalSurvivesRestartAndIsNeverRequeued`, Demo steps 6-7 |
| S6 | Use the destination time zone to determine "today" | `NextCheckCalculator` (`now.atZone(zone)`), `TimezoneResolver` | `ScheduleTest.sameInstantDifferentZones...` |
| S7 | Document the fallback when the zone is missing | ASSUMPTIONS.md (America/New_York, alternatives); `timezone_source=FALLBACK` shown by `show` | `ScheduleTest.missingTimezoneFallsBack...`, `CsvImporterTest.timezoneMissingOrInvalid...` |
| S8 | Document how an OFD scan is decided stale | ASSUMPTIONS.md; `StaleOfdPolicy` | `ScheduleTest.staleOfd_*`, `ofdWithPassedExpectedDate...` |

## Page 2: parallel fetching at scale
| # | PDF requirement | Implemented in | Proof |
|---|---|---|---|
| F1 | Configurable pool of worker threads fetching pages concurrently | `WorkerPool` (`--threads`, `worker.threads`) | `QueueConcurrencyTest.parallelWorkers...`; Load Run B |
| F2 | Thousands due at the same instant; queue them durably | `jobs` table (persisted), `CsvImporter`/`LoadTestRunner.seed` | Load test (5,000 due at once) |
| F3 | Each thread claims a distinct shipment | `JobClaimer` atomic `UPDATE ... RETURNING` | `QueueConcurrencyTest.sixteenThreadsClaimEveryJobExactlyOnce` |
| F4 | Cap in-flight requests per carrier across all threads | `CarrierGate` semaphore | `QueueConcurrencyTest.inFlightCapIsNeverExceeded...`; Load assertions (server-measured peak <= cap) |
| F5 | Cap request rate per carrier across all threads | `RateLimiter` token bucket in `CarrierGate` | `QueueConcurrencyTest.tokenBucket*`, `rateLimiterBoundsRealRate...`; Load assertion (max requests in any second) |
| F6 | A timed-out request releases its worker | `UspsClient` hard deadline, `FetchProcessor` `finally` release, `TIMEOUT` outcome | `UspsClientTest.timeoutAndConnectionRefused`, `WorkerFlowTest.timeoutIsRecordedReleasesPermit...` |
| F7 | If a worker crashes another can recover its job without duplicating scans | lease expiry + guarded one-transaction apply + idempotent events | `WorkerFlowTest.crashedWorkerLeaseIsRecovered...`, `QueueConcurrencyTest.leasedJobIsNotClaimableUntilLeaseExpires`; Load chaos run (killed OS process) |
| F8 | Delivery-day shipments get priority while six-hour checks continue to be served | `jobs.priority`, `JobClaimer` burst-ratio fairness | `QueueConcurrencyTest.fairnessSixHourJobsAreNotStarved...`, `priorityZeroFirstWhenBurstNotExceeded` |

## Load test
| # | PDF requirement | Implemented in | Proof |
|---|---|---|---|
| L1 | Generate 5,000 distinct synthetic USPS numbers due at once | `LoadTestRunner.seed` | Load report ("5000 completed / input") |
| L2 | Local HTTP server with fixed delay that records concurrent requests | `fake/FakeUspsServer` (`/stats`: current, peak, per-second max) | `FakeServerLoadTest.serverRecordsConcurrency...`; Load report |
| L3 | Same batch with one thread then 16, resetting the database between runs | `LoadTestRunner.runThroughput` (fresh DB file per run), `loadtest` command | Load report; `FakeServerLoadTest.miniLoadTest...` |
| L4 | Report elapsed time, shipments/min, peak simultaneous requests, p95 delay due -> request start | `ReportWriter` (from `fetches.due_at/started_at` and server stats) | `docs/LOADTEST.md` |
| L5 | Identify the machine and configured rate limits | `LoadTestRunner.machine()`, config table in report | `docs/LOADTEST.md` |
| L6 | 16-thread run overlaps requests, stays within caps, accounts for every shipment | assertions in `runThroughput` | `docs/LOADTEST.md` assertion list (all PASS) |
| L7 | Separate run: server returns temporary errors and a worker is interrupted mid-batch | `loadtest --chaos` (503 injection, separate OS process, `destroyForcibly`) | `docs/LOADTEST.md` chaos section |
| L8 | After recovery reconcile completed and pending jobs against the input; check events for duplicates | `store/Reconciler`, `reconcile` command | `docs/LOADTEST.md` (reconcile output, duplicate groups = 0) |
| L9 | Include the command and results | `docs/LOADTEST.md` | the file itself |

## What to submit / demonstrate
| # | PDF requirement | Implemented in | Proof |
|---|---|---|---|
| U1 | Code, setup instructions, sample CSV with synthetic identifiers, redacted page fixtures, tests | repo, README, `sample-data/sample.csv`, `src/test/resources/fixtures`, `src/test/java` | `mvnw verify` |
| U2 | A command to import the batch | `tracker import` | `CliTest`, README quick start |
| U3 | A command to run the worker | `tracker worker` | `CliTest`, README |
| U4 | A way to inspect one shipment's event history, last successful check and next scheduled check | `tracker show` | `CliTest`, Demo |
| D1 | Replay a shipment with expected delivery tomorrow; at 10 p.m. local next check = midnight; at midnight next = 12:30 a.m. | `DemoCmd`, `ReplayClient` | Demo steps 1-3, `ScheduleTest.demoScenario_10pm_midnight_1230am`, `DemoTest` |
| D2 | Replay the same page, restart the worker, then introduce a Delivered scan | Demo steps 4-6 | `DemoTest` |
| D3 | History has each distinct scan once; final status survives another restart; no further check | Demo step 7 | `DemoTest`, `WorkerFlowTest.deliveredIsTerminalSurvivesRestart...` |
| D4 | Show batch totals for tracked, unsupported and invalid inputs | `TotalsService`, Demo step 8, `tracker totals` | `CliTest`, `CsvImporterTest.sampleCsvIsFullyAccountedFor` |
| E1 | Evaluation: event extraction 30% / scheduling 20% / parallel 20% / integrity+recovery 20% / reproducibility 10% | see sections above | all of the above |
