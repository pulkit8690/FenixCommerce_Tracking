#!/usr/bin/env bash
# Wrapper: builds the jar if missing, then runs it.  Usage: ./scripts/tracker.sh import sample-data/sample.csv
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
jar="$root/target/tracker.jar"
if [ ! -f "$jar" ]; then
  echo "target/tracker.jar not found - building (mvnw package -DskipTests)..."
  (cd "$root" && ./mvnw -q -DskipTests package)
fi
cd "$root"   # relative paths (config/, data/) resolve against the repo root
exec java -jar "$jar" "$@"
