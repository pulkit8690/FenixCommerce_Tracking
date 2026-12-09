-- Schema v1. Instants are UTC text 'yyyy-MM-ddTHH:mm:ss.SSSZ' (sortable). Local dates are ISO yyyy-MM-dd.

CREATE TABLE import_batches (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  file_name TEXT,
  file_sha256 TEXT,
  imported_at TEXT NOT NULL
);

CREATE TABLE shipments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  carrier TEXT NOT NULL,
  tracking_number TEXT NOT NULL,
  dest_timezone TEXT,
  timezone_source TEXT NOT NULL CHECK (timezone_source IN ('CSV','FALLBACK')),
  current_status TEXT,
  status_raw_text TEXT,
  expected_delivery_date TEXT,
  expected_delivery_raw_text TEXT,
  is_terminal INTEGER NOT NULL DEFAULT 0,
  last_check_at TEXT,
  last_success_at TEXT,
  last_error TEXT,
  last_error_at TEXT,
  consecutive_failures INTEGER NOT NULL DEFAULT 0,
  next_check_at TEXT,
  schedule_reason TEXT,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  UNIQUE (carrier, tracking_number)
);
CREATE INDEX idx_shipments_next_check ON shipments(next_check_at);

CREATE TABLE input_rows (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  batch_id INTEGER NOT NULL REFERENCES import_batches(id),
  row_number INTEGER NOT NULL,
  raw_carrier TEXT,
  raw_tracking TEXT,
  raw_timezone TEXT,
  norm_carrier TEXT,
  norm_tracking TEXT,
  outcome TEXT NOT NULL CHECK (outcome IN ('TRACKED','DUPLICATE','UNSUPPORTED','INVALID')),
  reason TEXT,
  shipment_id INTEGER REFERENCES shipments(id)
);
CREATE INDEX idx_input_rows_batch ON input_rows(batch_id);
CREATE INDEX idx_input_rows_norm ON input_rows(norm_carrier, norm_tracking);

CREATE TABLE fetches (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  shipment_id INTEGER NOT NULL REFERENCES shipments(id),
  due_at TEXT,
  started_at TEXT NOT NULL,
  finished_at TEXT,
  http_status INTEGER,
  outcome TEXT NOT NULL CHECK (outcome IN ('OK','NO_HISTORY','PARSE_ERROR','NETWORK_ERROR','ACCESS_DENIED','RATE_LIMITED','TIMEOUT')),
  new_events_count INTEGER NOT NULL DEFAULT 0,
  error_detail TEXT,
  worker_id TEXT
);
CREATE INDEX idx_fetches_shipment ON fetches(shipment_id);

CREATE TABLE scan_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  shipment_id INTEGER NOT NULL REFERENCES shipments(id),
  event_key TEXT NOT NULL,
  description_raw TEXT NOT NULL,
  event_date_raw TEXT,
  event_time_raw TEXT,
  location_raw TEXT,
  scan_local_date TEXT,
  scan_local_datetime TEXT,
  scan_timezone TEXT,
  scan_tz_status TEXT NOT NULL CHECK (scan_tz_status IN ('KNOWN','ASSUMED','UNKNOWN')),
  page_seq INTEGER,
  first_seen_at TEXT NOT NULL,
  source_fetch_id INTEGER,
  UNIQUE (shipment_id, event_key)
);

CREATE TABLE jobs (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  shipment_id INTEGER NOT NULL UNIQUE REFERENCES shipments(id),
  carrier TEXT NOT NULL,
  due_at TEXT NOT NULL,
  priority INTEGER NOT NULL DEFAULT 1 CHECK (priority IN (0,1)),
  state TEXT NOT NULL CHECK (state IN ('PENDING','LEASED','DONE','FAILED')),
  lease_owner TEXT,
  lease_expires_at TEXT,
  attempts INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  enqueued_at TEXT NOT NULL,
  claimed_at TEXT,
  request_started_at TEXT
);
CREATE INDEX idx_jobs_claim ON jobs(state, due_at);

CREATE TABLE carrier_state (
  carrier TEXT PRIMARY KEY,
  paused_until TEXT,
  pause_reason TEXT
);
