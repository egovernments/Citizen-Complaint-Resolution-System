#!/bin/bash
# Black-box suite for novu-bridge: the real jar against real Postgres and Redpanda, with every
# HTTP dependency (Novu, egov-user, user-preferences, MDMS v2, localization) stubbed by WireMock.
# Nothing here depends on the Java or Spring version of the jar under test.
#
#   ./run.sh <jdk-image> <jar> [out-dir]          the jar on a JDK image (java -jar)
#   ./run.sh --image <service-image> [out-dir]     the built service image, with its own start.sh
#   ./run.sh eclipse-temurin:25-jre ../target/novu-bridge-1.1.0.jar /tmp/nb-bb
#
# Exit 0 = every check passed (a known failure, XFAIL, does not count; one that unexpectedly
# passes, XPASS, does). Results: <out-dir>/results.tsv, metrics.txt, service.log and the
# captured requests/records. Containers and the network are removed on exit (KEEP=1 keeps them).
set -uo pipefail

USAGE="usage: run.sh <jdk-image> <jar> [out-dir] | run.sh --image <service-image> [out-dir]"
if [ "${1:-}" = "--image" ]; then
  IMAGE=${2:?$USAGE}; JAR=""; shift 2
else
  IMAGE=${1:?$USAGE}; JAR=$(readlink -f "${2:?$USAGE}"); shift 2
fi
OUT=$(mkdir -p "${1:-./bb-out}" && readlink -f "${1:-./bb-out}")
HERE=$(cd "$(dirname "$0")" && pwd)
CONTRACT=$HERE/../src/main/resources/contract

P=${BB_PREFIX:-nb-bb}                 # container / network name prefix
NET=$P-net
SVC_PORT=${BB_SVC_PORT:-41180}         # host port of the service
STUB_PORT=${BB_STUB_PORT:-41181}       # host port of WireMock (admin API)
BASE=http://127.0.0.1:$SVC_PORT/novu-bridge
API=$BASE/novu-adapter/v1
STUB=http://127.0.0.1:$STUB_PORT
TOKEN=bb-employee-token
RECEIPT_SECRET=bb-receipt-secret
WIREMOCK_IMAGE=${BB_WIREMOCK_IMAGE:-wiremock/wiremock:3.13.1}
PG_IMAGE=${BB_PG_IMAGE:-postgres:15-alpine}
RP_IMAGE=${BB_RP_IMAGE:-egovio/redpanda:v24.1.1}

[ -z "$JAR" ] || [ -f "$JAR" ] || { echo "no jar at $JAR"; exit 2; }
for tool in docker curl jq; do command -v $tool >/dev/null || { echo "$tool is required"; exit 2; }; done

PASS=0; FAIL=0; XFAIL=0
: > "$OUT/results.tsv"
log() { echo "[$(date +%H:%M:%S)] $*"; }
ok() { PASS=$((PASS + 1)); printf 'PASS\t%s\n' "$1" | tee -a "$OUT/results.tsv"; }
ko() { FAIL=$((FAIL + 1)); printf 'FAIL\t%s\t%s\n' "$1" "${2:-}" | tee -a "$OUT/results.tsv"; }
# xfail <name> <known bug> <command...>: a check that fails today because of a known, unfixed bug.
# It is reported as XFAIL and does not fail the run. If it passes (XPASS) the run fails, so the
# check is turned back into a plain one when the bug is fixed.
xfail() {
  local name=$1 bug=$2; shift 2
  if "$@" >/dev/null 2>&1; then
    FAIL=$((FAIL + 1)); printf 'FAIL\t%s\tXPASS: expected to fail (%s) but passed; make it a plain check\n' "$name" "$bug" | tee -a "$OUT/results.tsv"
  else
    XFAIL=$((XFAIL + 1)); printf 'XFAIL\t%s\t%s\n' "$name" "$bug" | tee -a "$OUT/results.tsv"
  fi
}
# check <name> <command...>: the command's exit status decides; its output is kept on failure.
check() {
  local name=$1; shift
  local why
  if why=$("$@" 2>&1); then ok "$name"; else ko "$name" "$(echo "$why" | tr '\n' ' ' | cut -c1-600)"; fi
}
# wait_for <seconds> <command...>: retry once a second until the command succeeds.
wait_for() {
  local limit=$1; shift
  local i
  for ((i = 0; i < limit; i++)); do "$@" >/dev/null 2>&1 && return 0; sleep 1; done
  return 1
}

cleanup() {
  docker logs --tail 3000 "$P-svc" > "$OUT/service-tail.log" 2>&1 || true
  if [ "${KEEP:-0}" = 1 ]; then log "KEEP=1: leaving $P-* running"; return; fi
  docker rm -f "$P-svc" "$P-stub" "$P-rp" "$P-pg" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
}
trap cleanup EXIT

psql_q() { docker exec "$P-pg" psql -U postgres -d novubridge -At -v ON_ERROR_STOP=1 -c "$1"; }
rpk() { docker exec -i "$P-rp" rpk "$@"; }
produce() { # produce <topic> <key> <file|-> : one record, value = the compact JSON (or raw bytes)
  local topic=$1 key=$2 src=$3
  if [ "$src" = "-" ]; then cat; else jq -c . "$src"; fi | rpk topic produce "$topic" -k "$key" --compression none >/dev/null
}
row() { # row <transaction_id> : status|error_code|source_path|provider_ref|reference_number|event_name|tenant_id
  psql_q "SELECT status||'|'||COALESCE(last_error_code,'')||'|'||source_path||'|'||COALESCE(provider_ref,'')||'|'||COALESCE(reference_number,'')||'|'||event_name||'|'||tenant_id FROM nb_dispatch_log WHERE transaction_id='$1'"
}
row_count() { psql_q "SELECT count(*) FROM nb_dispatch_log WHERE transaction_id='$1'"; }
row_has_status() { [ "$(psql_q "SELECT status FROM nb_dispatch_log WHERE transaction_id='$1'")" = "$2" ]; }
# Requests WireMock received, newest first, as one JSON array.
stub_requests() { curl -fsS "$STUB/__admin/requests?limit=1000" | jq '[.requests[].request]'; }
# Bodies of the requests to <url> whose JSON body has $.transactionId == <txn>.
triggers_for() { stub_requests | jq --arg t "$2" --arg u "$1" '[.[] | select(.url == $u) | (.body | fromjson) | select(.transactionId == $t)]'; }
same_json() { # same_json <expected-file> <actual-file> : canonical equality, with the diff on failure
  diff <(jq -S . "$1") <(jq -S . "$2") && return 0
  return 1
}
http() { # http <method> <url> [body-file] [extra curl args...] -> writes $OUT/http.body, prints the status
  local method=$1 url=$2 body=${3:-}; shift 3 2>/dev/null || shift $#
  local args=(-sS -o "$OUT/http.body" -w '%{http_code}' -X "$method" "$url")
  [ -n "$body" ] && args+=(-H 'Content-Type: application/json' --data-binary "@$body")
  curl "${args[@]}" "$@"
}

# run_published <name> <docker run args...>: docker run -d, retried when a published host port is
# momentarily held (the assigned ports lie inside the host's ephemeral range, so a client socket can
# sit on one for a moment).
run_published() {
  local name=$1; shift
  local attempt err
  for attempt in 1 2 3 4 5 6; do
    if err=$(docker run -d --name "$name" "$@" 2>&1 >/dev/null); then return 0; fi
    docker rm -f "$name" >/dev/null 2>&1
    case "$err" in *"address already in use"*|*"port is already allocated"*) sleep 3 ;; *) echo "$err"; return 1 ;; esac
  done
  echo "$err"; return 1
}

# ------------------------------------------------------------------ infrastructure
log "jar $JAR on $IMAGE; output $OUT"
docker rm -f "$P-svc" "$P-stub" "$P-rp" "$P-pg" >/dev/null 2>&1 || true
docker network rm "$NET" >/dev/null 2>&1 || true
docker network create "$NET" >/dev/null || exit 3

docker run -d --name "$P-pg" --network "$NET" --memory 512m \
  -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=novubridge "$PG_IMAGE" >/dev/null || exit 3
docker run -d --name "$P-rp" --network "$NET" --memory 1g "$RP_IMAGE" \
  redpanda start --smp 1 --memory 512M --overprovisioned --node-id 0 --check=false \
  --kafka-addr PLAINTEXT://0.0.0.0:9092 --advertise-kafka-addr PLAINTEXT://$P-rp:9092 >/dev/null || exit 3
run_published "$P-stub" --network "$NET" --memory 256m -e JAVA_OPTS=-Xmx128m -p "$STUB_PORT:8080" \
  -v "$HERE/stubs/mappings:/home/wiremock/mappings:ro" "$WIREMOCK_IMAGE" --disable-banner || exit 3

wait_for 60 docker exec "$P-pg" pg_isready -U postgres -d novubridge || { echo "postgres did not start"; exit 3; }
wait_for 90 rpk cluster info || { echo "redpanda did not start"; exit 3; }
wait_for 60 curl -fsS "$STUB/__admin/mappings" || { echo "wiremock did not start"; exit 3; }
for t in complaints.domain.events notifications.events egov.core.notification.sms novu-bridge.dlq bb.poison; do
  rpk topic create "$t" -p 1 -r 1 >/dev/null || { echo "cannot create $t"; exit 3; }
done

# ------------------------------------------------------------------ the service
STUB_URL=http://$P-stub:8080
# The jar runs on the JDK image as `java -jar` (default heap); the service image runs its own
# start.sh, which reads the heap from JAVA_OPTS (BB_JAVA_OPTS, default -Xmx256m, the JVM's default
# for the 1 GB container in jar mode).
if [ -n "$JAR" ]; then
  SVC_RUN=(-v "$JAR:/app/novu-bridge.jar:ro"); SVC_CMD=("$IMAGE" java -jar /app/novu-bridge.jar)
else
  SVC_RUN=(-e "JAVA_OPTS=${BB_JAVA_OPTS:--Xmx256m}"); SVC_CMD=("$IMAGE")
fi
T0=$(date +%s%N)
run_published "$P-svc" --network "$NET" --memory 1g -p "$SVC_PORT:8290" \
  "${SVC_RUN[@]}" \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://$P-pg:5432/novubridge \
  -e SPRING_DATASOURCE_USERNAME=postgres -e SPRING_DATASOURCE_PASSWORD=postgres \
  -e SPRING_FLYWAY_URL=jdbc:postgresql://$P-pg:5432/novubridge \
  -e SPRING_FLYWAY_USER=postgres -e SPRING_FLYWAY_PASSWORD=postgres \
  -e SPRING_KAFKA_BOOTSTRAP_SERVERS=$P-rp:9092 -e KAFKA_CONFIG_BOOTSTRAP_SERVER_CONFIG=$P-rp:9092 \
  -e NOVU_BASE_URL=$STUB_URL/novu -e NOVU_API_KEY=bb-novu-api-key-0123456789 \
  -e NOVU_BRIDGE_PREFERENCE_HOST=$STUB_URL/user-preference \
  -e NOVU_BRIDGE_USER_HOST=$STUB_URL -e NOVU_BRIDGE_MDMS_HOST=$STUB_URL -e NOVU_BRIDGE_LOCALIZATION_HOST=$STUB_URL \
  -e NOVU_BRIDGE_CORE_SMS_DEFAULT_TENANT=ke -e NOVU_BRIDGE_CORE_SMS_COUNTRY_CODE=+254 \
  -e NOVU_BRIDGE_RECEIPTS_SECRET=$RECEIPT_SECRET -e NOVU_BRIDGE_INTERNAL_USER_UUID=bb-internal-uuid \
  -e NOVU_BRIDGE_KAFKA_INPUT_TOPICS=complaints.domain.events,notifications.events,bb.poison \
  "${SVC_CMD[@]}" || exit 3

health_up() { [ "$(curl -fsS "$BASE/health" | jq -r .status)" = UP ]; }
if wait_for 180 health_up; then
  T1=$(date +%s%N)
  ok "C01 service starts and /health answers UP"
else
  ko "C01 service starts and /health answers UP" "not UP within 180 s"
  docker logs "$P-svc" 2>&1 | tail -60
  exit 1
fi
STARTUP_MS=$(( (T1 - T0) / 1000000 ))
STARTED_LINE=$(docker logs "$P-svc" 2>&1 | grep -o 'Started NovuBridgeApp in [0-9.]* seconds[^)]*)' | head -1)
RSS_START=$(docker exec "$P-svc" sh -c 'grep VmRSS /proc/1/status' | awk '{print $2}')

curl -sS "$BASE/health" > "$OUT/health.json"   # kept for comparison; only the status is a contract
check "C02 /health answers status UP" test "$(jq -r .status "$OUT/health.json")" = UP
if [ -z "$JAR" ]; then
  # The command the Ansible deploy runs inside the container (there on port 8080).
  check "C02b the image's wget reaches /health" docker exec "$P-svc" wget -qO- http://127.0.0.1:8290/novu-bridge/health
fi

# ------------------------------------------------------------------ Flyway
EXPECTED_COLUMNS="attempt_count:integer:NO,channel:character varying:NO,created_time:bigint:NO,delivered_time:bigint:YES,event_id:character varying:NO,event_name:character varying:NO,id:uuid:NO,is_test:boolean:NO,last_error_code:character varying:YES,last_error_message:text:YES,last_modified_time:bigint:NO,module:character varying:NO,provider_ref:character varying:YES,provider_response_jsonb:jsonb:YES,recipient_value:character varying:NO,reference_number:character varying:YES,source_path:character varying:NO,status:character varying:NO,template_key:character varying:YES,template_version:character varying:YES,tenant_id:character varying:NO,transaction_id:character varying:NO"
c03() {
  local got
  got=$(psql_q "SELECT string_agg(version||':'||success, ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE version IS NOT NULL")
  [ "$got" = "20260217124000:true,20260325120000:true,20260701000000:true,20260916120000:true,20260921130000:true,20261007120000:true" ] || { echo "got $got"; return 1; }
}
c04() {
  local cols idx
  cols=$(psql_q "SELECT string_agg(column_name||':'||data_type||':'||is_nullable, ',' ORDER BY column_name) FROM information_schema.columns WHERE table_name='nb_dispatch_log'")
  [ "$cols" = "$EXPECTED_COLUMNS" ] || { echo "columns: $cols"; return 1; }
  idx=$(psql_q "SELECT indexdef FROM pg_indexes WHERE indexname='uk_nb_dispatch_txn_channel_recipient'")
  [ "$idx" = "CREATE UNIQUE INDEX uk_nb_dispatch_txn_channel_recipient ON public.nb_dispatch_log USING btree (transaction_id, channel, recipient_value)" ] || { echo "index: $idx"; return 1; }
}
c05() {
  local got
  got="$(psql_q "SELECT count(*) FROM information_schema.columns WHERE table_name='nb_tenant_account'")|$(psql_q "SELECT count(*) FROM pg_indexes WHERE tablename='nb_tenant_account' AND indexname='nb_tenant_account_pkey'")"
  [ "$got" = "17|1" ] || { echo "got $got"; return 1; }
}
check "C03 Flyway applied all six migrations, in order, successfully" c03
check "C04 nb_dispatch_log has the migrated columns and unique key" c04
check "C05 nb_tenant_account exists with its primary key" c05

# ------------------------------------------------------------------ HTTP
status_and_json() { # status_and_json <got-status> <want-status> <expected-file> <actual-file>
  [ "$1" = "$2" ] || { echo "status $1, want $2: $(head -c 400 "$4")"; return 1; }
  same_json "$3" "$4"
}
status_and_text() { # status_and_text <got-status> <want-status> <expected-text> <actual-file>
  [ "$1" = "$2" ] || { echo "status $1, want $2"; return 1; }
  [ "$(cat "$4")" = "$3" ] || { echo "body: $(cat "$4")"; return 1; }
}

s=$(http GET "$API/contract/envelope" "" -H "Accept: application/json"); cp "$OUT/http.body" "$OUT/contract-envelope.json"
check "C06 GET contract/envelope serves the published schema" status_and_json "$s" 200 "$CONTRACT/envelope-v1.schema.json" "$OUT/contract-envelope.json"

s=$(http POST "$API/dispatch/_validate" "$HERE/fixtures/validate-request.json"); cp "$OUT/http.body" "$OUT/validate.no-token.txt"
check "C07 _validate without a token is 401 with the filter's body" status_and_text "$s" 401 '{"error":"missing bearer token"}' "$OUT/validate.no-token.txt"

s=$(http POST "$API/dispatch/_validate" "$HERE/fixtures/validate-request.json" -H "Authorization: Bearer $TOKEN")
jq '.responseInfo.ts = 0' "$OUT/http.body" > "$OUT/validate.response.json" 2>/dev/null || cp "$OUT/http.body" "$OUT/validate.response.json"
check "C08 _validate with an employee token answers the dry-run response" status_and_json "$s" 200 "$HERE/expected/validate-response.json" "$OUT/validate.response.json"
c09() { stub_requests | jq -e --arg u "/user/_details?access_token=$TOKEN" '[.[] | select(.url == $u and .method == "POST" and .body == "{}")] | length == 1' >/dev/null; }
check "C09 the token was introspected once at egov-user /user/_details with body {}" c09

printf '{"RequestInfo": {"apiId": "bb"}, "event": {' > "$OUT/malformed.json"
s=$(http POST "$API/dispatch/_validate" "$OUT/malformed.json" -H "Authorization: Bearer $TOKEN"); cp "$OUT/http.body" "$OUT/malformed.response.json"
check "C10 malformed JSON is 400 with tracer's error body" status_and_json "$s" 400 "$HERE/expected/error-malformed-json.json" "$OUT/malformed.response.json"

s=$(http GET "$API/no-such-endpoint" "" -H "Authorization: Bearer $TOKEN"); cp "$OUT/http.body" "$OUT/not-found.response.json"
check "C11 an unknown path is 400 with tracer's error body" status_and_json "$s" 400 "$HERE/expected/error-not-found.json" "$OUT/not-found.response.json"

# ------------------------------------------------------------------ Kafka: consumers ready
assigned() { rpk group describe novu-bridge 2>/dev/null | awk -v t="$1" '$1 == t' | grep -q .; }
wait_for 90 assigned complaints.domain.events; wait_for 30 assigned egov.core.notification.sms
c12() {
  local t
  for t in complaints.domain.events notifications.events egov.core.notification.sms bb.poison; do
    assigned "$t" || { echo "not assigned: $t"; return 1; }
  done
}
check "C12 the novu-bridge group is assigned all four input topics" c12
sleep 3  # the core-SMS listener starts at the log end (auto.offset.reset=latest) once it has a position

# ------------------------------------------------------------------ Kafka: a rendered SMS envelope
TXN=BB-PGR-0001:ASSIGN:PENDINGATLME:u1:SMS
produce complaints.domain.events bb-env-1 "$HERE/fixtures/envelope-sms.json"
wait_for 60 row_has_status "$TXN" SENT
is() { [ "$1" = "$2" ] || { echo "got [$1] want [$2]"; return 1; }; }
one_and_same() { # one_and_same <expected-file> <array-file>
  [ "$(jq length "$2")" = 1 ] || { echo "$(jq length "$2") matching requests"; return 1; }
  jq '.[0]' "$2" > "$2.first"
  same_json "$1" "$2.first"
}
check "C13 a rendered SMS envelope is SENT and recorded" is "$(row "$TXN")" \
  "SENT||PRERENDERED|$TXN|BB-PGR-0001|COMPLAINTS.WORKFLOW.ASSIGN|ke.bomet"
triggers_for /novu/v1/events/trigger "$TXN" > "$OUT/trigger-sms.json"
check "C14 Novu trigger body for the SMS envelope" one_and_same "$HERE/expected/novu-trigger-sms.json" "$OUT/trigger-sms.json"
stub_requests | jq '[.[] | select(.url == "/novu/v1/subscribers") | (.body | fromjson) | select(.subscriberId == "ke.bomet:u1:SMS")]' > "$OUT/identify-sms.json"
check "C15 Novu subscriber upsert body for the SMS envelope" one_and_same "$HERE/expected/novu-identify-sms.json" "$OUT/identify-sms.json"
c16() {
  stub_requests | jq -e '[.[] | select(.url | startswith("/novu/"))] | length > 0
    and all(.headers.Authorization == "ApiKey bb-novu-api-key-0123456789")
    and all(if .method == "POST" then (.headers["Content-Type"] | startswith("application/json")) else true end)' >/dev/null
}
check "C16 every Novu call carries the ApiKey (and POSTs a JSON content type)" c16
stub_requests | jq '[.[] | select(.url == "/user-preference/v1/_search") | (.body | fromjson) | select(.criteria.userId == "u1")]' > "$OUT/preference-u1.json"
check "C17 the consent check sent the preference search body" one_and_same "$HERE/expected/preference-search-u1.json" "$OUT/preference-u1.json"
stub_requests | jq '[.[] | select(.url == "/mdms-v2/v2/_search") | (.body | fromjson) | select(.MdmsCriteria.schemaCode == "NOTIFICATIONS.Channel")] | unique' > "$OUT/mdms-channel.json"
check "C18 the channel policy read MDMS v2 at the state tenant" one_and_same "$HERE/expected/mdms-channel-search.json" "$OUT/mdms-channel.json"

# ------------------------------------------------------------------ Kafka: replay, email, refusals
produce complaints.domain.events bb-env-1 "$HERE/fixtures/envelope-sms.json"
TXN_EMAIL=BB-PGR-0002:RESOLVE:RESOLVED:u2:EMAIL
produce complaints.domain.events bb-env-email-1 "$HERE/fixtures/envelope-email.json"
wait_for 60 row_has_status "$TXN_EMAIL" SENT
c19() {
  is "$(psql_q "SELECT count(*)||':'||max(status) FROM nb_dispatch_log WHERE transaction_id='$TXN'")" "1:SENT" || return 1
  is "$(triggers_for /novu/v1/events/trigger "$TXN" | jq length)" 1
}
check "C19 a redelivered envelope is not sent twice" c19
check "C20 an EMAIL envelope is SENT" is "$(row "$TXN_EMAIL")" \
  "SENT||PRERENDERED|$TXN_EMAIL|BB-PGR-0002|COMPLAINTS.WORKFLOW.RESOLVE|ke.bomet"
triggers_for /novu/v1/events/trigger "$TXN_EMAIL" > "$OUT/trigger-email.json"
check "C21 Novu trigger body for the EMAIL envelope" one_and_same "$HERE/expected/novu-trigger-email.json" "$OUT/trigger-email.json"

produce complaints.domain.events bb-env-bad-1 "$HERE/fixtures/envelope-invalid.json"
produce notifications.events bb-env-bad-2 "$HERE/fixtures/envelope-unsupported-type.json"
produce complaints.domain.events bb-env-denied "$HERE/fixtures/envelope-denied.json"
wait_for 60 row_has_status BB-DENIED-1:SMS SKIPPED
wait_for 30 row_has_status BB-BAD-2:SMS REJECTED
check "C22 an envelope without renderedBody is REJECTED" is "$(row BB-BAD-1:SMS)" \
  "REJECTED|NB_INVALID_EVENT|PRERENDERED||BB-PGR-0001|COMPLAINTS.WORKFLOW.ASSIGN|ke.bomet"
check "C23 an unknown eventType is REJECTED" is "$(row BB-BAD-2:SMS)" \
  "REJECTED|NB_UNSUPPORTED_EVENT_TYPE|PRERENDERED||BB-PGR-0001|COMPLAINTS.WORKFLOW.ASSIGN|ke.bomet"
c24() {
  is "$(row BB-DENIED-1:SMS)" "SKIPPED|NB_PREFERENCE_DENIED|PRERENDERED||BB-PGR-0001|COMPLAINTS.WORKFLOW.ASSIGN|ke.bomet" || return 1
  is "$(triggers_for /novu/v1/events/trigger BB-DENIED-1:SMS | jq length)" 0
}
check "C24 a recipient who revoked SMS is SKIPPED, never triggered" c24

dlq_records() { rpk topic consume novu-bridge.dlq -o start -n "$1" --format json 2>/dev/null; }
wait_for 30 dlq_records 2
dlq_records 2 | jq -s '.' > "$OUT/dlq.json"
jq '[.[] | {headers: ([.headers[]? | {(.key): .value}] | add), value: (.value | fromjson)}] | sort_by(.value.event.eventId)' \
  "$OUT/dlq.json" > "$OUT/dlq.normalized.json"
check "C25 both refusals are dead-lettered with the published DLQ shape and headers" same_json \
  "$HERE/expected/dlq-records.json" "$OUT/dlq.normalized.json"

# ------------------------------------------------------------------ Kafka: core SMS (login OTP)
EXPIRY=$(( $(date +%s) * 1000 + 600000 ))
sed "s/__EXPIRY__/$EXPIRY/" "$HERE/fixtures/core-sms-otp.json" > "$OUT/core-sms-otp.json"
produce egov.core.notification.sms otp-1 "$OUT/core-sms-otp.json"
core_sent() { [ "$(psql_q "SELECT count(*) FROM nb_dispatch_log WHERE event_name='CORE.SMS.OTP' AND status='SENT' AND tenant_id='ke'")" = 1 ]; }
wait_for 60 core_sent
check "C26 a core OTP SMS (national number, no tenant) is SENT at the default tenant" core_sent
CORE_TXN=$(psql_q "SELECT transaction_id FROM nb_dispatch_log WHERE event_name='CORE.SMS.OTP' LIMIT 1")
triggers_for /novu/v1/events/trigger "$CORE_TXN" \
  | jq --arg e "$EXPIRY" 'map(.transactionId = "<core-txn>" | if .payload.expiryTime == ($e | tonumber) then .payload.expiryTime = "<expiry>" else . end)' > "$OUT/trigger-core-sms.json"
check "C27 Novu trigger body for the core OTP (E.164 completed with +254)" one_and_same \
  "$HERE/expected/novu-trigger-core-sms.json" "$OUT/trigger-core-sms.json"

# ------------------------------------------------------------------ Kafka: a thin (resolved) PGR event
produce complaints.domain.events bb-thin-1 "$HERE/fixtures/thin-apply.json"
thin_sent() { [ "$(psql_q "SELECT count(*) FROM nb_dispatch_log WHERE source_path='RESOLVED' AND status='SENT'")" -ge 1 ]; }
wait_for 60 thin_sent
psql_q "SELECT status||'|'||source_path||'|'||event_name||'|'||channel||'|'||tenant_id||'|'||reference_number||'|'||COALESCE(template_key,'')||'|'||transaction_id FROM nb_dispatch_log WHERE source_path='RESOLVED' ORDER BY transaction_id" > "$OUT/thin-rows.txt"
check "C28 a thin APPLY event is resolved, rendered and SENT to the citizen" diff "$HERE/expected/thin-rows.txt" "$OUT/thin-rows.txt"
THIN_TXN=$(psql_q "SELECT transaction_id FROM nb_dispatch_log WHERE source_path='RESOLVED' LIMIT 1")
triggers_for /novu/v1/events/trigger "$THIN_TXN" > "$OUT/trigger-thin.json"
check "C29 Novu trigger body for the resolved event (template + localization)" one_and_same \
  "$HERE/expected/novu-trigger-thin.json" "$OUT/trigger-thin.json"

# ------------------------------------------------------------------ Kafka: failures that must not wedge
produce notifications.events bb-thin-unbindable "$HERE/fixtures/thin-unbindable.json"
sleep 3
produce notifications.events bb-env-after-throw "$HERE/fixtures/envelope-after-throw.json"
wait_for 60 row_has_status BB-AFTER-THROW:SMS SENT
c30() {
  is "$(row BB-AFTER-THROW:SMS | cut -d'|' -f1)" SENT || return 1
  is "$(psql_q "SELECT count(*) FROM nb_dispatch_log WHERE event_id='bb-thin-unbindable'")" 0
}
check "C30 a record the listener cannot bind is dropped, and the next one is still processed" c30

# ------------------------------------------------------------------ receipts and the Logs API
s=$(curl -sS -o "$OUT/receipt.bad-secret.txt" -w '%{http_code}' -X POST "$API/receipts/novu" -H 'Content-Type: application/json' \
  -H 'X-Receipt-Secret: wrong' --data '{"transactionId":"x","status":"delivered"}')
check "C33 a receipt with the wrong secret is 401" status_and_text "$s" 401 '{"error":"bad receipt secret"}' "$OUT/receipt.bad-secret.txt"
s=$(curl -sS -o "$OUT/receipt.response.json" -w '%{http_code}' -X POST "$API/receipts/novu" -H 'Content-Type: application/json' \
  -H "X-Receipt-Secret: $RECEIPT_SECRET" --data "{\"transactionId\":\"$TXN\",\"status\":\"delivered\"}")
c34() {
  status_and_json "$s" 200 "$HERE/expected/receipt-response.json" "$OUT/receipt.response.json" || return 1
  is "$(psql_q "SELECT status||':'||(delivered_time IS NOT NULL) FROM nb_dispatch_log WHERE transaction_id='$TXN'")" "DELIVERED:true"
}
check "C34 a delivered receipt moves the SENT row to DELIVERED" c34

s=$(curl -sS -o "$OUT/logs.response.json" -w '%{http_code}' -H "Authorization: Bearer $TOKEN" \
  "$API/logs?tenantId=ke.bomet&transactionId=$TXN")
jq '(.. | objects | select(has("createdTime"))) |= (.createdTime = 0 | .lastModifiedTime = 0 | .id = "<uuid>"
      | (if .deliveredTime then .deliveredTime = 1 else . end))
    | (.. | objects | select(has("ts"))) |= (.ts = 0)' "$OUT/logs.response.json" > "$OUT/logs.normalized.json" 2>/dev/null \
  || cp "$OUT/logs.response.json" "$OUT/logs.normalized.json"
check "C35 GET /logs answers the ledger row in its published shape" status_and_json "$s" 200 \
  "$HERE/expected/logs-response.json" "$OUT/logs.normalized.json"

# ------------------------------------------------------------------ offsets are committed
sleep 6
rpk group describe novu-bridge > "$OUT/group.txt" 2>&1
c36() { # lag of each input partition (an empty, never-committed partition shows "-"), by column name
  awk 'f && $1 ~ /^(complaints\.domain\.events|notifications\.events|egov\.core\.notification\.sms|bb\.poison)$/ {
         n++; if (!($lag == "0" || ($lag == "-" && $end == "0"))) bad = bad " " $1 ":" $lag }
       $1 == "TOPIC" { f = 1; for (i = 1; i <= NF; i++) { if ($i == "LAG") lag = i; if ($i == "LOG-END-OFFSET") end = i } }
       END { if (n != 4 || bad != "") { print "rows=" n " lag:" bad; exit 1 } }' "$OUT/group.txt"
}
check "C36 every input partition is committed to its end (lag 0)" c36

RSS_END=$(docker exec "$P-svc" sh -c 'grep VmRSS /proc/1/status' | awk '{print $2}')
docker logs "$P-svc" > "$OUT/service.log" 2>&1

# ------------------------------------------------------------------ last: a record that is not JSON
# Run last: on the code as found, it wedges the partition and logs a stack trace on every poll.
printf 'this is not json at all\n' | produce bb.poison poison-1 -
sleep 3
produce bb.poison bb-env-after-poison "$HERE/fixtures/envelope-after-poison.json"
produce complaints.domain.events bb-env-after-poison-2 "$HERE/fixtures/envelope-after-poison-other-topic.json"
wait_for 30 row_has_status BB-AFTER-POISON:SMS SENT
wait_for 10 row_has_status BB-AFTER-POISON-2:SMS SENT
# Known, pre-existing bug (unchanged by the Java 25 / Boot 4 migration): tracer's HashMapDeserializer
# has no ErrorHandlingDeserializer around it, so one record that is not JSON fails on every poll,
# the partition never moves past it, and the consumer stops for its other topics too.
POISON_BUG="known bug: one non-JSON record wedges the consumer (no ErrorHandlingDeserializer)"
xfail "C31 a record that is not JSON does not wedge its partition" "$POISON_BUG" is "$(row BB-AFTER-POISON:SMS | cut -d'|' -f1)" SENT
xfail "C32 ...nor the consumer's other topics" "$POISON_BUG" is "$(row BB-AFTER-POISON-2:SMS | cut -d'|' -f1)" SENT
dlq_end() { rpk topic describe novu-bridge.dlq -p | awk '$1 == 0 {print $NF}'; }
check "C37 the bad records were not dead-lettered (still exactly two DLQ records)" is "$(dlq_end)" 2
docker logs --since 10s "$P-svc" 2>&1 | grep -c "SerializationException" > "$OUT/poison-serialization-exception-lines.txt"

# ------------------------------------------------------------------ metrics
JAVA_VERSION=$(docker exec "$P-svc" java -version 2>&1 | head -1)
{
  echo "image: $IMAGE"
  echo "java: $JAVA_VERSION"
  if [ -n "$JAR" ]; then echo "jar: $JAR ($(stat -c %s "$JAR") bytes)"; else echo "mode: service image (start.sh)"; fi
  echo "startup_ms_to_health_up: $STARTUP_MS"
  echo "spring_started_line: $STARTED_LINE"
  echo "rss_kb_after_startup: $RSS_START"
  echo "rss_kb_after_suite (before the poison step): $RSS_END"
  echo "serialization_exception_lines_in_last_10s: $(cat "$OUT/poison-serialization-exception-lines.txt")"
  echo "checks_passed: $PASS"
  echo "checks_failed: $FAIL"
  echo "checks_xfail (known bugs): $XFAIL"
} | tee "$OUT/metrics.txt"

echo "black-box: $PASS passed, $FAIL failed, $XFAIL known failures (XFAIL), $((PASS + FAIL + XFAIL)) run"
[ "$FAIL" = 0 ]
