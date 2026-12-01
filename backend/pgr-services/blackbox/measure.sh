#!/bin/bash
# Startup time and RSS of one or more builds, interleaved, against the same infrastructure as
# run.sh. Prints one line per run and a median per label.
# Usage: measure.sh <runs> <label>=<jdk-image>,<jar> | <label>=<service-image> [...]
#   (a spec without a jar runs the built service image as is, like run.sh --image)
# BB_XMX sets the heap (default 384m, as run.sh).
set -uo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"
RUNS=$1; shift
trap bb_down EXIT
bb_down; bb_infra_up || exit 1
FIX="$BB_DIR/fixtures"
declare -A STARTS RSSES
# unmeasured warm-up with the first build: its Flyway creates the schema, then the seed goes in
spec_image() { local r=${1#*=}; echo "${r%%,*}"; }
spec_jar() { local r=${1#*=}; [[ $r == *,* ]] && echo "${r#*,}"; }
BB_EXTRA_ARGS=(); bb_svc_up "$(spec_image "$1")" "$(spec_jar "$1")"
wait_for 180 health curl -sf "$SVC_URL/health" || exit 1
psql_q < "$BB_DIR/sql/seed.sql" > /dev/null || exit 1
for ((r = 1; r <= RUNS; r++)); do
  for spec in "$@"; do
    label=${spec%%=*}; image=$(spec_image "$spec"); jar=$(spec_jar "$spec")
    docker rm -f "$BB_SVC" > /dev/null 2>&1
    BB_EXTRA_ARGS=()
    bb_svc_up "$image" "$jar"
    wait_for 180 health curl -sf "$SVC_URL/health" || { echo "$label run $r: not healthy"; docker logs "$BB_SVC" | tail -20; exit 1; }
    wait_for 60 "Started line" sh -c "docker logs $BB_SVC 2>&1 | grep -q 'Started PGRApp in'"
    started=$(docker logs "$BB_SVC" 2>&1 | grep -oE 'Started PGRApp in [0-9.]+' | grep -oE '[0-9.]+$' | head -1)
    # same light workload each time: 20 searches + 5 counts as a citizen
    for ((i = 0; i < 20; i++)); do
      curl -s -o /dev/null -H 'Content-Type: application/json' -d @"$FIX/citizen-requestinfo.json" \
        "$SVC_URL/v2/request/_search?tenantId=pg.citya&serviceRequestId=PG-PGR-BB-0001"
    done
    for ((i = 0; i < 5; i++)); do
      curl -s -o /dev/null -H 'Content-Type: application/json' -d @"$FIX/citizen-requestinfo.json" "$SVC_URL/v2/request/_count?tenantId=pg.citya"
    done
    sleep 5
    rss=$(docker exec "$BB_SVC" sh -c 'grep VmRSS /proc/1/status' | awk '{print $2}')
    echo "$label run=$r started_s=$started rss_kb=$rss"
    STARTS[$label]="${STARTS[$label]:-} $started"; RSSES[$label]="${RSSES[$label]:-} $rss"
  done
done
median() { tr ' ' '\n' | grep -v '^$' | sort -g | awk '{a[NR]=$1} END {print a[int((NR+1)/2)]}'; }
for spec in "$@"; do
  label=${spec%%=*}
  echo "MEDIAN $label started_s=$(echo "${STARTS[$label]}" | median) rss_kb=$(echo "${RSSES[$label]}" | median) (runs: $RUNS, heap ${BB_XMX:-384m})"
done
