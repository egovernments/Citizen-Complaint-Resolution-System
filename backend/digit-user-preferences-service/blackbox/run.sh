#!/bin/bash
#
# Black-box suite for digit-user-preferences-service: the built jar, run as a
# real process against a real PostgreSQL, checked from outside with curl, jq
# and psql only. Nothing here knows which Java or Spring Boot version built the
# jar, so the same script judges a build before and after a platform upgrade.
#
#   blackbox/run.sh <jdk-image> <jar-path> [out-dir]      the jar on a JDK image (java -jar)
#   blackbox/run.sh --image <service-image> [out-dir]     the built image, with its own start.sh
#   blackbox/run.sh eclipse-temurin:25-jre target/digit-user-preferences-service-2.0.0.jar /tmp/bb
#
# See blackbox/README.md for what each phase covers. Exit status is non-zero if
# any check failed. Every container and the network are removed on exit.
set -uo pipefail

usage() { echo "usage: $0 <jdk-image> <jar-path> [out-dir] | $0 --image <service-image> [out-dir]" >&2; exit 2; }
[ $# -ge 2 ] || usage
if [ "$1" = "--image" ]; then
    IMAGE="$2"; JAR=""
else
    IMAGE="$1"; JAR="$(readlink -f "$2")"
fi
OUT="$(mkdir -p "${3:-./blackbox-out}" && cd "${3:-./blackbox-out}" && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
SERVICE_DIR="$(dirname "$HERE")"

PREFIX="${BB_PREFIX:-up-bb}"
PORT="${BB_PORT:-41200}"
PG_IMAGE="${BB_PG_IMAGE:-postgres:15-alpine}"
JAVA_OPTS="${BB_JAVA_OPTS:--Xms128m -Xmx384m}"
NET="${PREFIX}-net"
PG="${PREFIX}-pg"
SVC="${PREFIX}-svc"
BASE="http://127.0.0.1:${PORT}"
API="${BASE}/user-preference/v1"
CODE="USER_NOTIFICATION_PREFERENCES"

mkdir -p "$OUT/snapshots"
: > "$OUT/checks.tsv"
PASSED=0
FAILED=0

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

cleanup() {
    docker rm -f "$SVC" "$PG" >/dev/null 2>&1
    docker network rm "$NET" >/dev/null 2>&1
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# ── check bookkeeping ───────────────────────────────────────────────────────
record() { # record <PASS|FAIL> <id> <description> [detail]
    printf '%s\t%s\t%s\t%s\n' "$2" "$1" "$3" "${4-}" >> "$OUT/checks.tsv"
    if [ "$1" = PASS ]; then
        PASSED=$((PASSED + 1)); printf '  PASS %-8s %s\n' "$2" "$3"
    else
        FAILED=$((FAILED + 1)); printf '  FAIL %-8s %s -- %s\n' "$2" "$3" "${4-}"
    fi
}

expect_eq() { # expect_eq <id> <actual> <expected> <description>
    if [ "$2" = "$3" ]; then record PASS "$1" "$4"; else record FAIL "$1" "$4" "expected '$3', got '$2'"; fi
}

expect_match() { # expect_match <id> <actual> <ERE> <description>
    if printf '%s' "$2" | grep -Eq -- "$3"; then record PASS "$1" "$4"; else record FAIL "$1" "$4" "'$2' !~ /$3/"; fi
}

# ── HTTP and SQL helpers ────────────────────────────────────────────────────
STATUS=""; BODY=""; CTYPE=""
call() { # call <METHOD> <URL> [BODY] [CONTENT-TYPE]
    local method="$1" url="$2" payload="${3-}" ctype="${4:-application/json}" meta
    if [ -n "$payload" ]; then
        meta=$(curl -s -m 60 -o "$OUT/.body" -w '%{http_code} %{content_type}' -X "$method" "$url" \
            -H "Content-Type: ${ctype}" --data-binary "$payload")
    else
        meta=$(curl -s -m 60 -o "$OUT/.body" -w '%{http_code} %{content_type}' -X "$method" "$url")
    fi
    STATUS="${meta%% *}"; CTYPE="${meta#* }"; BODY="$(cat "$OUT/.body" 2>/dev/null)"
}
jqb() { printf '%s' "$BODY" | jq -r "$1" 2>/dev/null; }

DB="user_preferences"
sql() { docker exec "$PG" psql -U postgres -d "$DB" -tA -F '|' -c "$1" 2>&1; }

# Responses minus the fields that change on every run, for diffing two runs.
snapshot() { # snapshot <name>
    printf '%s' "$BODY" | jq -S 'del(.responseInfo.ts)
        | if (.preferences | type) == "array"
          then .preferences |= map(del(.id) | del(.auditDetails.createdTime) | del(.auditDetails.lastModifiedTime))
          else . end' \
        > "$OUT/snapshots/$1.json" 2>/dev/null || printf '%s' "$BODY" > "$OUT/snapshots/$1.raw"
    printf '%s %s\n' "$STATUS" "$CTYPE" > "$OUT/snapshots/$1.meta"
}

# ── infrastructure ──────────────────────────────────────────────────────────
wait_pg() {
    local i
    for i in $(seq 1 120); do
        # TCP, not the socket: the image's init server listens on the socket only.
        docker exec "$PG" pg_isready -q -h 127.0.0.1 -U postgres 2>/dev/null && return 0
        sleep 0.5
    done
    return 1
}

START_MS=""
start_service() { # start_service <db-name> <label>
    local db="$1" label="$2" t0 t1 i code
    docker rm -f "$SVC" >/dev/null 2>&1
    t0=$(date +%s%3N)
    # CONNECTIONTIMEOUT, not CONNECTION_TIMEOUT: the underscore form binds as
    # spring.datasource.hikari.connection.timeout, and resolving "connection"
    # calls HikariDataSource.getConnection(), which starts and seals the pool
    # before the remaining properties are bound, so the service fails to start.
    # Jar mode runs `java -jar` on the mounted jar; image mode runs the image's own start.sh,
    # which takes the heap from JAVA_OPTS. BB_SVC_USER (e.g. 10001:10001) runs it as that user.
    local run=(--name "$SVC" --network "$NET" --memory 1g ${BB_SVC_USER:+--user "$BB_SVC_USER"}
        -p "127.0.0.1:${PORT}:8080"
        -e DB_HOST="$PG" -e DB_PORT=5432 -e DB_NAME="$db" -e DB_USER=postgres -e DB_PASSWORD=postgres
        -e DB_SSL_MODE=disable -e SPRING_FLYWAY_ENABLED=true -e SERVER_PORT=8080
        -e SERVER_CONTEXT_PATH=/user-preference
        -e SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT=5000)
    if [ -n "$JAR" ]; then
        docker run -d "${run[@]}" -v "${JAR}:/app/app.jar:ro" "$IMAGE" java $JAVA_OPTS -jar /app/app.jar >/dev/null || return 1
    else
        docker run -d "${run[@]}" -e JAVA_OPTS="$JAVA_OPTS" "$IMAGE" >/dev/null || return 1
    fi
    for i in $(seq 1 1800); do
        code=$(curl -s -m 2 -o /dev/null -w '%{http_code}' "${BASE}/health")
        if [ "$code" = 200 ]; then
            t1=$(date +%s%3N); START_MS=$((t1 - t0))
            log "service up ($label) in ${START_MS} ms"
            return 0
        fi
        if [ "$(docker inspect -f '{{.State.Running}}' "$SVC" 2>/dev/null)" != true ]; then
            log "service container exited during startup ($label)"; return 1
        fi
        sleep 0.1
    done
    return 1
}

save_logs() { docker logs "$SVC" > "$OUT/service-$1.log" 2>&1; }

log "image=$IMAGE jar=$JAR out=$OUT"
for tool in docker curl jq; do command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 2; }; done
[ -z "$JAR" ] || [ -f "$JAR" ] || { echo "jar not found: $JAR" >&2; exit 2; }
docker image inspect "$IMAGE" >/dev/null 2>&1 || { echo "image not present locally: $IMAGE" >&2; exit 2; }
docker image inspect "$PG_IMAGE" >/dev/null 2>&1 || { echo "image not present locally: $PG_IMAGE" >&2; exit 2; }

cleanup
docker network create "$NET" >/dev/null || exit 1
docker run -d --name "$PG" --network "$NET" --memory 512m \
    -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB="$DB" \
    "$PG_IMAGE" >/dev/null || exit 1
wait_pg || { echo "postgres did not become ready" >&2; exit 1; }

# ── 1. startup on an empty database (in-app Flyway, standalone mode) ────────
echo; log "1. startup and Flyway"
if start_service "$DB" first; then
    record PASS S1 "service starts on an empty database and /health turns 200"
else
    record FAIL S1 "service starts on an empty database and /health turns 200" "see service-first.log"
    save_logs first
    printf 'checks=%d passed=%d failed=%d\n' $((PASSED + FAILED)) "$PASSED" "$FAILED" | tee "$OUT/summary.txt"
    exit 1
fi
FIRST_START_MS="$START_MS"

expect_eq F1 "$(sql "SELECT version || '|' || success FROM digit_user_preferences_service_schema WHERE version IS NOT NULL ORDER BY installed_rank")" \
    "20260205120000|true" "Flyway applied V20260205120000 into the namespaced history table"
expect_eq F2 "$(sql "SELECT string_agg(column_name || ':' || data_type, ',' ORDER BY ordinal_position) FROM information_schema.columns WHERE table_name = 'user_preference'")" \
    "id:uuid,user_id:character varying,tenant_id:character varying,preference_code:character varying,payload:jsonb,created_by:character varying,created_time:bigint,last_modified_by:character varying,last_modified_time:bigint" \
    "user_preference has the migration's columns and types"
expect_eq F3 "$(sql "SELECT string_agg(indexname, ',' ORDER BY indexname) FROM pg_indexes WHERE tablename = 'user_preference'")" \
    "idx_user_preference_code,idx_user_preference_created_time,idx_user_preference_payload_gin,idx_user_preference_tenant_id,idx_user_preference_unique,idx_user_preference_user_id,idx_user_preference_user_tenant,user_preference_pkey" \
    "every index of the migration exists"
expect_eq F4 "$(sql "SELECT count(*) FROM pg_tables WHERE tablename = 'flyway_schema_history'")" "0" \
    "Flyway's default history table name is not used"

# ── 2. health and actuator surface ──────────────────────────────────────────
echo; log "2. health"
call GET "${BASE}/health"
expect_eq H1 "$STATUS" "200" "/health is 200"
expect_eq H2 "$(printf '%s' "$BODY" | jq -S -c . 2>/dev/null)" '{"components":{"database":{"status":"UP"}},"status":"UP"}' \
    "/health body is exactly status + the one database component, no details"
snapshot health-up
call GET "${BASE}/user-preference/health"
expect_eq H3 "$STATUS" "404" "/health is not served under the API context path"
call GET "${BASE}/info"
expect_eq H4 "$STATUS" "200" "/info is exposed"
if [ -z "$JAR" ]; then
    # The compose healthcheck runs this inside the container (docker-compose.egov-digit.yaml).
    if docker exec "$SVC" sh -c 'wget -qO- http://127.0.0.1:8080/health >/dev/null 2>&1'; then
        record PASS H5 "the image's wget healthcheck reaches /health"
    else
        record FAIL H5 "the image's wget healthcheck reaches /health" "wget failed inside the container"
    fi
fi
for ep in env beans configprops loggers heapdump metrics; do
    call GET "${BASE}/${ep}"
    expect_match "H5-${ep}" "$STATUS" '^(404|405)$' "/${ep} is not exposed"
done

# ── 3. the acceptance script, unchanged ─────────────────────────────────────
echo; log "3. test_apis.sh"
BASE_URL="$BASE" bash "$SERVICE_DIR/test_apis.sh" > "$OUT/test_apis.out" 2>&1
TA_RC=$?
TA_PASS=$(sed 's/\x1b\[[0-9;]*m//g' "$OUT/test_apis.out" | grep -c '^  ✓')
TA_FAIL=$(sed 's/\x1b\[[0-9;]*m//g' "$OUT/test_apis.out" | grep -c '^  ✗')
sed 's/\x1b\[[0-9;]*m//g' "$OUT/test_apis.out" | grep '^  [✓✗]' > "$OUT/test_apis.results"
if [ "$TA_RC" = 0 ] && [ "$TA_FAIL" = 0 ] && [ "$TA_PASS" -gt 0 ]; then
    record PASS T1 "test_apis.sh: ${TA_PASS} assertions passed"
else
    record FAIL T1 "test_apis.sh" "rc=$TA_RC passed=$TA_PASS failed=$TA_FAIL (see test_apis.out)"
fi

# ── 4. what lands in the table ──────────────────────────────────────────────
echo; log "4. rows written"
NOW_MS=$(date +%s%3N)
call POST "${API}/_upsert" '{
  "RequestInfo": { "apiId": "bb", "ver": "1.0", "msgId": "bb-1", "userInfo": { "uuid": "bb-user-1", "tenantId": "pg.citya" } },
  "preference": {
    "userId": "bb-user-1", "tenantId": "pg.citya", "preferenceCode": "USER_NOTIFICATION_PREFERENCES",
    "payload": { "preferredLanguage": "en_IN",
      "consent": { "WHATSAPP": { "status": "GRANTED", "scope": "GLOBAL" },
                   "SMS": { "status": "GRANTED", "scope": "TENANT", "tenantId": "pg.citya" } } }
  }
}'
expect_eq D1 "$STATUS" "200" "create returns 200"
expect_match D2 "$CTYPE" '^application/json' "API responses are application/json"
snapshot create-notification
BB1_ID=$(jqb '.preferences[0].id')
expect_eq D3 "$(sql "SELECT id || '|' || user_id || '|' || tenant_id || '|' || preference_code || '|' || created_by || '|' || last_modified_by || '|' || (created_time = last_modified_time) FROM user_preference WHERE user_id = 'bb-user-1'")" \
    "${BB1_ID}|bb-user-1|pg.citya|${CODE}|bb-user-1|bb-user-1|true" "the row carries the response id, key and audit columns"
CT=$(sql "SELECT created_time FROM user_preference WHERE user_id = 'bb-user-1'")
if [ -n "$CT" ] && [ "$CT" -ge $((NOW_MS - 60000)) ] && [ "$CT" -le $((NOW_MS + 60000)) ] 2>/dev/null; then
    record PASS D4 "created_time is epoch milliseconds of now"
else
    record FAIL D4 "created_time is epoch milliseconds of now" "created_time=$CT now=$NOW_MS"
fi
expect_eq D5 "$(sql "SELECT jsonb_typeof(payload) || '|' || (payload->>'preferredLanguage') || '|' || (payload->'consent'->'SMS'->>'tenantId') || '|' || (payload->'consent'->'WHATSAPP'->>'scope') FROM user_preference WHERE user_id = 'bb-user-1'")" \
    "object|en_IN|pg.citya|GLOBAL" "the payload is stored as a jsonb document, keys as sent"
expect_eq D6 "$(jqb '.preferences[0].auditDetails.createdTime')" "$CT" "the response's createdTime is the stored one"

call POST "${API}/_upsert" '{
  "RequestInfo": { "userInfo": { "uuid": "bb-editor", "roles": [ { "code": "SUPERUSER", "tenantId": "pg" } ] } },
  "preference": { "userId": "bb-user-1", "tenantId": "pg.citya", "preferenceCode": "USER_NOTIFICATION_PREFERENCES",
    "payload": { "preferredLanguage": "hi_IN" } }
}'
expect_eq D7 "$STATUS" "200" "update by a tenant admin returns 200"
snapshot update-notification
expect_eq D8 "$(sql "SELECT count(*) || '|' || min(id::text) || '|' || min(created_by) || '|' || min(last_modified_by) || '|' || min(payload::text) || '|' || bool_and(last_modified_time >= created_time) FROM user_preference WHERE user_id = 'bb-user-1'")" \
    "1|${BB1_ID}|bb-user-1|bb-editor|{\"preferredLanguage\": \"hi_IN\"}|true" "the update rewrote the one row: payload replaced, creation audit kept"

call POST "${API}/_upsert" '{"RequestInfo":{},"preference":{"userId":"bb-null","preferenceCode":"USER_PROFILE","payload":null}}'
expect_eq D9 "$STATUS:$(jqb '.preferences[0].payload | type')" "200:null" "an explicit null payload is accepted and echoed as null"
expect_eq D10 "$(sql "SELECT jsonb_typeof(payload) FROM user_preference WHERE user_id = 'bb-null'")" "null" \
    "an explicit null payload is stored as jsonb null, not {}"

# ── 5. payload fidelity through Jackson and jsonb ───────────────────────────
echo; log "5. payload fidelity"
FIDELITY='{"big":12345678901234567890,"dec":1.10,"exp":1e3,"neg":-7,"frac":0.1,"uni":"ünï ✓ 🚀","esc":"a\"b\\c\n\t","gone":null,"list":[1,null,"x",true],"nested":{"a":{"b":[false,{}]}},"empty":{},"none":[]}'
call POST "${API}/_upsert" "{\"RequestInfo\":{},\"preference\":{\"userId\":\"bb-fidelity\",\"preferenceCode\":\"USER_PROFILE\",\"payload\":${FIDELITY}}}"
expect_eq P1 "$STATUS" "200" "a payload of every JSON type is accepted"
snapshot fidelity-create
printf '%s' "$BODY" | jq -c '.preferences[0].payload' > "$OUT/snapshots/fidelity-create.payload" 2>/dev/null
case "$BODY" in *'"big":12345678901234567890'*) record PASS P2 "a 20-digit integer is echoed exactly";;
    *) record FAIL P2 "a 20-digit integer is echoed exactly" "$BODY";; esac
expect_eq P3 "$(sql "SELECT (payload->>'big') || '|' || (payload->>'uni') || '|' || jsonb_typeof(payload->'gone') || '|' || (payload->'list')::text || '|' || ((payload->>'esc') = E'a\"b\\\\c\\n\\t') FROM user_preference WHERE user_id = 'bb-fidelity'")" \
    "12345678901234567890|ünï ✓ 🚀|null|[1, null, \"x\", true]|true" "the stored document keeps the big integer, unicode, nulls, arrays and escapes"
sql "SELECT payload::text FROM user_preference WHERE user_id = 'bb-fidelity'" > "$OUT/snapshots/fidelity-stored.jsonb"
call POST "${API}/_search" '{"RequestInfo":{},"criteria":{"userId":"bb-fidelity"}}'
snapshot fidelity-search
printf '%s' "$BODY" | jq -c '.preferences[0].payload' > "$OUT/snapshots/fidelity-search.payload" 2>/dev/null
expect_eq P4 "$(jqb '.preferences[0].payload | [.uni, (.gone|type), (.list|length), (.nested.a.b[1]|type), (.empty|type), (.none|length)] | map(tostring) | join("|")')" \
    "ünï ✓ 🚀|null|4|object|object|0" "the search returns the same document"
case "$BODY" in *'"big":12345678901234567890'*) record PASS P5 "the 20-digit integer survives the read back";;
    *) record FAIL P5 "the 20-digit integer survives the read back" "$BODY";; esac

# ── 6. repeated writes past pgjdbc's prepareThreshold ───────────────────────
echo; log "6. repeated writes"
ok=0
for i in $(seq 1 12); do
    call POST "${API}/_upsert" "{\"RequestInfo\":{},\"preference\":{\"userId\":\"bb-pt-$i\",\"tenantId\":\"pg.bb\",\"preferenceCode\":\"USER_PROFILE\",\"payload\":{\"n\":$i}}}"
    [ "$STATUS" = 200 ] && ok=$((ok + 1))
    sleep 0.01   # distinct created_time per row, so the newest-first order below is total
done
for i in $(seq 1 12); do
    call POST "${API}/_upsert" "{\"RequestInfo\":{},\"preference\":{\"userId\":\"bb-pt-$i\",\"tenantId\":\"pg.bb\",\"preferenceCode\":\"USER_PROFILE\",\"payload\":{\"n\":$((i * 100))}}}"
    [ "$STATUS" = 200 ] && ok=$((ok + 1))
done
expect_eq R1 "$ok" "24" "12 creates then 12 updates all return 200 (uuid/jsonb casts hold after server-side prepare)"
expect_eq R2 "$(sql "SELECT count(*) || '|' || sum((payload->>'n')::int) FROM user_preference WHERE tenant_id = 'pg.bb'")" "12|7800" \
    "12 rows, each carrying its updated payload"
call POST "${API}/_search" '{"RequestInfo":{},"criteria":{"tenantId":"pg.bb","limit":3,"offset":2}}'
expect_eq R3 "$STATUS|$(jqb '[.pagination.limit, .pagination.offset, .pagination.totalCount, (.preferences|length)] | map(tostring) | join(",")')" \
    "200|3,2,12,3" "paging over the rows echoes limit, offset and the total"
expect_eq R4 "$(jqb '[.preferences[].userId] | join(",")')" "bb-pt-10,bb-pt-9,bb-pt-8" "results are newest first"

# ── 7. error bodies from the real servlet container ─────────────────────────
echo; log "7. error shapes"
call POST "${API}/_nope" '{}'
expect_eq E1 "$STATUS|$(jqb '.Errors[0].code')" "404|NOT_FOUND" "unknown path: 404 with Errors[0].code NOT_FOUND"
expect_match E2 "$CTYPE" '^application/json' "the 404 body is application/json"
snapshot err-404
call GET "${API}/_search"
expect_eq E3 "$STATUS|$(jqb '.Errors[0].code')" "405|METHOD_NOT_ALLOWED" "GET on _search: 405 METHOD_NOT_ALLOWED"
call POST "${API}/_search" 'not json' 'text/plain'
expect_eq E4 "$STATUS|$(jqb '.Errors[0].code')" "415|UNSUPPORTED_MEDIA_TYPE" "text/plain body: 415 UNSUPPORTED_MEDIA_TYPE"
call POST "${API}/_upsert" '{"RequestInfo":{},"preference":'
expect_eq E5 "$STATUS|$(jqb '.Errors[0].code')|$(jqb '.Errors[0].message')|$(jqb 'has("responseInfo")')" \
    "400|INVALID_JSON|Invalid JSON format|false" "truncated JSON: 400 INVALID_JSON, no parser text, no responseInfo"
snapshot err-400-json
call POST "${API}/_upsert" '{"RequestInfo":{"msgId":"bb-e6"},"preference":{"userId":"u","tenantId":"p","preferenceCode":"","payload":{}}}'
expect_eq E6 "$STATUS|$(jqb '[.Errors[].code] | join(",")')|$(jqb '.responseInfo.status')|$(jqb '.responseInfo.msgId')" \
    "400|INVALID_PREFERENCE_CODE,INVALID_PREFERENCE_CODE,INVALID_TENANT_ID|failed|bb-e6" "validation: every error, in order, with responseInfo echoed"
snapshot err-400-validation

# ── 8. database outage and recovery ─────────────────────────────────────────
echo; log "8. database outage"
docker stop -t 10 "$PG" >/dev/null
call GET "${BASE}/health"
expect_eq O1 "$STATUS|$(printf '%s' "$BODY" | jq -S -c . 2>/dev/null)" '503|{"components":{"database":{"status":"DOWN"}},"status":"DOWN"}' \
    "/health is 503 DOWN with the database component DOWN"
snapshot health-down
call POST "${API}/_upsert" '{"RequestInfo":{"msgId":"bb-o2"},"preference":{"userId":"bb-outage","preferenceCode":"USER_PROFILE","payload":{}}}'
expect_eq O2 "$STATUS|$(jqb '.Errors[0].code')|$(jqb '.Errors[0].message')|$(jqb '.responseInfo.msgId')" \
    "500|INTERNAL_ERROR|failed to check existing preference|bb-o2" "a write during the outage is a 500 INTERNAL_ERROR with the fixed message"
case "$BODY" in *[Pp][Ss][Qq][Ll]*|*postgres*|*Exception*|*jdbc*|*Hikari*) record FAIL O3 "the 500 body leaks no driver or exception text" "$BODY";;
    *) record PASS O3 "the 500 body leaks no driver or exception text";; esac
docker start "$PG" >/dev/null && wait_pg
recovered=""
for i in $(seq 1 90); do
    [ "$(curl -s -m 10 -o /dev/null -w '%{http_code}' "${BASE}/health")" = 200 ] && { recovered=yes; break; }
    sleep 1
done
expect_eq O4 "${recovered:-no}" "yes" "/health returns to 200 once the database is back"
call POST "${API}/_upsert" '{"RequestInfo":{},"preference":{"userId":"bb-outage","preferenceCode":"USER_PROFILE","payload":{"after":"outage"}}}'
expect_eq O5 "$STATUS" "200" "writes succeed again after the outage"

# ── 9. resource use, shutdown, restart on the same database ─────────────────
echo; log "9. restart"
RSS_KB=$(docker exec "$SVC" sh -c "awk '/VmRSS/{print \$2}' /proc/1/status" 2>/dev/null)
CG_MEM=$(docker stats --no-stream --format '{{.MemUsage}}' "$SVC" 2>/dev/null)
save_logs first
STARTED_LINE=$(grep -o 'Started [A-Za-z]* in [0-9.]* seconds[^)]*)' "$OUT/service-first.log" | head -1)
t0=$(date +%s%3N)
docker stop -t 40 "$SVC" >/dev/null
STOP_MS=$(( $(date +%s%3N) - t0 ))
EXIT_CODE=$(docker inspect -f '{{.State.ExitCode}}' "$SVC")
save_logs first
if [ "$STOP_MS" -lt 35000 ]; then record PASS X1 "SIGTERM stops the service within the 30s shutdown window (${STOP_MS} ms)";
else record FAIL X1 "SIGTERM stops the service within the 30s shutdown window" "${STOP_MS} ms"; fi

if start_service "$DB" restart; then
    record PASS X2 "the service restarts on the already-migrated database"
else
    record FAIL X2 "the service restarts on the already-migrated database" "see service-restart.log"
fi
save_logs restart
expect_eq X3 "$(sql "SELECT count(*) FROM digit_user_preferences_service_schema")" "1" "the restart applied nothing new"
call POST "${API}/_search" '{"RequestInfo":{},"criteria":{"userId":"bb-user-1"}}'
expect_eq X4 "$STATUS|$(jqb '.preferences[0].id')|$(jqb '.preferences[0].payload.preferredLanguage')" "200|${BB1_ID}|hi_IN" \
    "data written before the restart is served after it"

# ── 10. adopting a database the Go service created ──────────────────────────
echo; log "10. Go-era database"
docker exec "$PG" psql -U postgres -q -c "CREATE DATABASE goera" >/dev/null
DB=goera
sql "CREATE TABLE user_preference (id uuid PRIMARY KEY, user_id varchar(64) NOT NULL, tenant_id varchar(64),
       preference_code varchar(128) NOT NULL, payload jsonb NOT NULL DEFAULT '{}', created_by varchar(64) NOT NULL,
       created_time bigint NOT NULL, last_modified_by varchar(64) NOT NULL, last_modified_time bigint NOT NULL);
     INSERT INTO user_preference VALUES
       ('aaaaaaaa-0000-0000-0000-000000000001','go-user','',  'USER_NOTIFICATION_PREFERENCES','{\"preferredLanguage\":\"en_IN\"}','go',1,'go',1),
       ('bbbbbbbb-0000-0000-0000-000000000002','go-user',NULL,'USER_NOTIFICATION_PREFERENCES','{\"preferredLanguage\":\"hi_IN\"}','go',2,'go',2),
       ('cccccccc-0000-0000-0000-000000000003','go-user','pg.citya','USER_NOTIFICATION_PREFERENCES','{}','go',3,'go',3);" > /dev/null
docker stop -t 40 "$SVC" >/dev/null
if start_service goera goera; then
    record PASS G1 "the service starts on a Go-era database that has rows but no Flyway history"
else
    record FAIL G1 "the service starts on a Go-era database that has rows but no Flyway history" "see service-goera.log"
fi
save_logs goera
expect_eq G2 "$(sql "SELECT string_agg(coalesce(version,'-') || ':' || type || ':' || success, ',' ORDER BY installed_rank) FROM digit_user_preferences_service_schema")" \
    "1:BASELINE:true,20260205120000:SQL:true" "Flyway baselined the existing schema, then applied the migration"
expect_eq G3 "$(sql "SELECT string_agg(id::text, ',' ORDER BY id) FROM user_preference")" \
    "aaaaaaaa-0000-0000-0000-000000000001,cccccccc-0000-0000-0000-000000000003" "the duplicate global row collapsed onto the lowest id"
expect_eq G4 "$(sql "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_user_preference_unique'")" "1" "the unique index was built"
call POST "${API}/_search" '{"RequestInfo":{},"criteria":{"userId":"go-user","limit":10}}'
expect_eq G5 "$STATUS|$(jqb '.pagination.totalCount')|$(jqb '[.preferences[] | .payload.preferredLanguage // "-"] | sort | join(",")')" "200|2|-,en_IN" \
    "the API serves the adopted rows"

# ── summary ─────────────────────────────────────────────────────────────────
TOTAL=$((PASSED + FAILED))
{
    printf 'image=%s\njar=%s\n' "$IMAGE" "${JAR:-(none: service image, start.sh)}"
    printf 'checks=%d passed=%d failed=%d\n' "$TOTAL" "$PASSED" "$FAILED"
    printf 'test_apis_passed=%s test_apis_failed=%s\n' "$TA_PASS" "$TA_FAIL"
    printf 'startup_ms_first=%s (docker run -> first 200 on /health)\n' "$FIRST_START_MS"
    printf 'boot_log_line=%s\n' "${STARTED_LINE:-n/a}"
    printf 'rss_kb_after_suite=%s\ncgroup_mem_after_suite=%s\n' "${RSS_KB:-n/a}" "${CG_MEM:-n/a}"
    printf 'stop_ms=%s exit_code=%s\n' "$STOP_MS" "$EXIT_CODE"
} | tee "$OUT/summary.txt"
rm -f "$OUT/.body"
[ "$FAILED" -eq 0 ]
