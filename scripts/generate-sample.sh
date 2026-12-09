#!/usr/bin/env bash
# Generates sample-data/sample.csv with SYNTHETIC identifiers only.
# USPS IMpb numbers: "9400100000000000" + 6-digit counter -> obviously fake (all-zero body, no valid check digit).
# S10: EA000000NNNUS, 10-digit: 00000000NN, UPS: 1Z0000000000000NNN, FedEx: 99999999NNNN, DHL: 1111111NNN, OnTrac: C0000000000NNNN.
set -euo pipefail
out="$(dirname "$0")/../sample-data/sample.csv"
tzs=("America/New_York" "America/Chicago" "America/Denver" "America/Los_Angeles" "America/Phoenix" "America/Anchorage" "Pacific/Honolulu" "" "Mars/Olympus" "EST")
{
echo "carrier,tracking_number,destination_timezone"
for i in $(seq 1 60); do
  n=$(printf '9400100000000000%06d' "$i"); tz=${tzs[$(( (i-1) % ${#tzs[@]} ))]}
  case $((i % 6)) in 0) c="USPS";; 1) c="usps";; 2) c="U.S.P.S.";; 3) c="United States Postal Service";; 4) c="USPS";; 5) c="US Postal Service";; esac
  [ $((i % 10)) -eq 0 ] && n="$(echo "$n" | sed -E 's/^(.{4})(.{4})(.{4})(.{4})(.{4})(.*)$/\1 \2 \3 \4 \5 \6/')"
  echo "$c,$n,$tz"
done
for i in $(seq 1 8); do echo "USPS,$(printf 'EA000000%03dUS' "$i"),America/New_York"; done
for i in $(seq 1 5); do echo "USPS,$(printf '00000000%02d' "$i"),America/Chicago"; done   # leading zeros preserved
for i in $(seq 1 10); do echo "UPS,$(printf '1Z0000000000000%03d' "$i"),America/New_York"; done
for i in $(seq 1 8); do echo "FedEx,$(printf '99999999%04d' "$i"),America/Chicago"; done
for i in $(seq 1 6); do echo "DHL,$(printf '1111111%03d' "$i"),America/Denver"; done
for i in $(seq 1 6); do echo "OnTrac,$(printf 'C0000000000%04d' "$i"),America/Los_Angeles"; done
# duplicates (same carrier+number after normalisation)
echo "USPS,9400100000000000000001,America/New_York"
echo "usps, 9400100000000000000002 ,America/Chicago"
echo "U.S.P.S.,9400 1000 0000 0000 0000 03,America/Denver"
echo "USPS,EA000000001US,America/New_York"
echo "UPS,1Z0000000000000001,America/New_York"
echo "FedEx,999999990001,America/Chicago"
echo "DHL,1111111001,America/Denver"
echo "USPS,0000000001,America/Chicago"
# missing carrier: detectable / not detectable
echo ",9400100000000000000999,America/Chicago"
echo ",EA000000999US,America/Chicago"
echo ",1Z0000000000000999,America/New_York"
echo ",12345,America/New_York"
echo ",0000000777,America/New_York"
# bad USPS formats
echo "USPS,94001000000000,America/Chicago"
echo "USPS,ABC123,America/Chicago"
echo "USPS,,America/Chicago"
echo "USPS,EA000000001CA,America/Chicago"
echo "USPS,9.40010000000000E+21,America/Chicago"
echo "UPS,1.0000000E+15,America/New_York"
# blank rows
echo ",,"
echo ""
echo ",,"
} > "$out"
echo "wrote $out ($(wc -l < "$out") lines)"
