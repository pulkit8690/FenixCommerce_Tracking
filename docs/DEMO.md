# Demo

Two ways to see the PDF scenario: a **deterministic** scripted demo (seconds, no network) and a **real-time** demo (watch the worker live against the fake server). All pages and numbers are synthetic.

## 1. Deterministic demo

```powershell
.\mvnw.cmd -q -DskipTests package
java -jar target\tracker.jar demo          # or: .\scripts\tracker.ps1 demo
```
```bash
./scripts/tracker.sh demo
```
Uses a controllable clock (starts at 22:00 America/Chicago on 2025-10-07; options `--date`, `--zone`), a temporary database, replayed synthetic pages. After every step it prints `show` and a self-check (`[OK]` / `[!!]`); exit code is 0 only if all checks pass (also covered by `DemoTest`).

| step | what happens | proves |
|---|---|---|
| 1 | import a shipment; page says expected delivery **tomorrow** | import, job due now |
| 2 | 10:00 p.m. fetch | next check = **00:00 local** (`START_OF_DELIVERY_DAY`) |
| 3 | clock = midnight, fetch | next check = **00:30 local** (`EXPECTED_TODAY_30_MIN`) |
| 4 | 00:30, **replay the same page** | **0 new events** (5 -> 5) |
| 5 | **restart** (close DB, new connection, new `WorkerPool`) | nothing fetched before the persisted time; fetch happens exactly at the stored `next_check_at` |
| 6 | 13:20, page now contains **Out for Delivery + Delivered** scans | final scan stored, `DELIVERED`, `next check: none`, job `DONE`, 7 distinct scans |
| 7 | **restart again** two days later | still `DELIVERED`, no job active, **no request made**, each scan exactly once |
| 8 | import `sample-data/sample.csv` | batch totals: tracked / duplicate / **unsupported** / **invalid** (numbers masked) |

Excerpt (step 2 -> 3):
```
Next check (UTC)   : 2025-10-08T05:00:00.000Z
Next check (local) : 2025-10-08 00:00:00 GMT-05:00 (-05:00)
Schedule reason    : START_OF_DELIVERY_DAY
...
Next check (local) : 2025-10-08 00:30:00 GMT-05:00 (-05:00)
Schedule reason    : EXPECTED_TODAY_30_MIN
```

## 2. Real-time demo (minutes/seconds instead of hours)

`config/demo.properties` sets the six-hour interval to 2 minutes and the 30-minute interval to 20 seconds (retries 5 s, lease 30 s, 2 threads).

Terminal 1 - fake USPS (serves synthetic pages, 200 ms delay):
```powershell
java -jar target\tracker.jar fake-server --port 8099 --delay 200ms --scenario in_transit_expected
```
Terminal 2 - import one synthetic number and run the worker with the demo config:
```powershell
Set-Content demo.csv "carrier,tracking_number,destination_timezone`nUSPS,9400100000000000000001,America/Chicago"
java -jar target\tracker.jar --config config\demo.properties import demo.csv
java -jar target\tracker.jar --config config\demo.properties worker --base-url http://127.0.0.1:8099/go/TrackConfirmAction
```
Terminal 3 - watch and steer:
```powershell
java -jar target\tracker.jar --config config\demo.properties show 9400100000000000000001      # next check ~2 min out (SIX_HOUR scaled)
curl "http://127.0.0.1:8099/admin/scenario?name=out_for_delivery&number=9400100000000000000001"   # page now says Out for Delivery
java -jar target\tracker.jar --config config\demo.properties show 9400100000000000000001      # after the next check: OFD_30_MIN -> 20 s cadence
curl "http://127.0.0.1:8099/admin/scenario?name=delivered&number=9400100000000000000001"
java -jar target\tracker.jar --config config\demo.properties show 9400100000000000000001      # DELIVERED, next check none
curl http://127.0.0.1:8099/stats                                                                  # request counts / concurrency
```
bash: same commands with `printf 'carrier,tracking_number,destination_timezone\nUSPS,9400100000000000000001,America/Chicago\n' > demo.csv` and `./scripts/tracker.sh`.
Scenarios: `in_transit_expected, expected_tomorrow, expected_today, out_for_delivery, delivered, rescheduled, delayed, delivery_attempted, no_history, not_found, missing_expected, missing_time_location, late_scan_v1, late_scan_v2, access_denied, changed_layout, many_scans, return_to_sender, available_for_pickup`.
Try `access_denied` to watch the carrier pause (`config\demo.properties` pause = 30 s), then switch back, and `changed_layout` to see `PARSE_ERROR` keep the old scans (`show --fetches`).
Ctrl+C the worker for a graceful shutdown (in-flight jobs finish, leases released); start it again to see it resume from the stored schedule.
