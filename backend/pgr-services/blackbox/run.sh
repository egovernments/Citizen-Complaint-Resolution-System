#!/bin/bash
# Black-box suite for pgr-services: runs the service jar on a given JDK image against real
# Postgres + Redpanda, with every egov HTTP dependency stubbed by WireMock, and checks HTTP
# responses, outbound calls, Kafka messages and database rows. Java- and Spring-agnostic:
# bash, curl, jq, docker exec (psql, rpk).
#
# Usage: run.sh <jdk-image> <jar-path> [out-dir] [--record]   the jar on a JDK image (java -jar)
#        run.sh --image <service-image> [out-dir] [--record]   the built service image as is
#   --record  rewrite expected/*.json from this run (do this only on the reference build)
# Exit code: 0 when every check passed, 1 otherwise.
set -uo pipefail

usage() { echo "usage: $0 <jdk-image> <jar-path> [out-dir] [--record] | $0 --image <service-image> [out-dir] [--record]" >&2; exit 2; }
[ $# -ge 2 ] || usage
if [ "$1" = "--image" ]; then
  IMAGE=$2; JAR=""; shift 2
else
  IMAGE=$1
  JAR=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
  [ -f "$JAR" ] || { echo "jar not found: $JAR" >&2; exit 2; }
  shift 2
fi
OUT=${1:-$(pwd)/bb-out}
RECORD=0
[ "${2:-}" = "--record" ] && RECORD=1

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"
EXPECTED="$BB_DIR/expected"
FIX="$BB_DIR/fixtures"
mkdir -p "$OUT/actual" "$EXPECTED"
OUT=$(cd "$OUT" && pwd)
: > "$OUT/checks.tsv"
PASS=0; FAIL=0; INFO=0

cleanup() {
  docker logs "$BB_SVC" > "$OUT/svc.log" 2>&1 || true
  curl -s "$STUB_ADMIN/requests" > "$OUT/stub-journal.json" 2>/dev/null || true
  bb_down
}
trap cleanup EXIT

pass() { PASS=$((PASS + 1)); printf 'PASS\t%s\t%s\n' "$1" "${2:-}" >> "$OUT/checks.tsv"; log "PASS $1"; }
fail() { FAIL=$((FAIL + 1)); printf 'FAIL\t%s\t%s\n' "$1" "${2:-}" >> "$OUT/checks.tsv"; log "FAIL $1 :: ${2:-}"; }
info() { INFO=$((INFO + 1)); printf 'INFO\t%s\t%s\n' "$1" "${2:-}" >> "$OUT/checks.tsv"; log "INFO $1 :: ${2:-}"; }
check() { # check <name> <detail-on-failure> <command...>
  local name=$1 detail=$2; shift 2
  if "$@"; then pass "$name"; else fail "$name" "$detail"; fi
}
jqt() { jq -e "$2" "$1" >/dev/null 2>&1; } # jqt <file> <filter that must be true>

# post <name> <path?query> <body-file> : writes $OUT/actual/<name>.json and .status
post() {
  local name=$1 path=$2 body=$3 ctype=${4:-application/json}
  curl -s -o "$OUT/actual/$name.json" -w '%{http_code}' -H "Content-Type: $ctype" \
    --data-binary @"$body" "$SVC_URL$path" > "$OUT/actual/$name.status"
}
status_of() { cat "$OUT/actual/$1.status"; }

# snapshot <name> <json-file>: normalized, key-sorted comparison with expected/<name>.json.
# A difference in key ORDER only is reported as INFO (JSON objects are unordered).
snapshot() {
  local name=$1 file=$2 got="$OUT/actual/$1.norm.json"
  jq -S -L "$BB_DIR" 'include "normalize"; norm' "$file" > "$got" 2>/dev/null \
    || { fail "snapshot:$name" "not JSON: $(head -c 200 "$file")"; return; }
  if [ $RECORD = 1 ]; then cp "$got" "$EXPECTED/$name.json"; pass "snapshot:$name" "recorded"; return; fi
  if [ ! -f "$EXPECTED/$name.json" ]; then fail "snapshot:$name" "no expected/$name.json"; return; fi
  if diff -u "$EXPECTED/$name.json" "$got" > "$OUT/actual/$1.diff"; then
    pass "snapshot:$name"
  else
    fail "snapshot:$name" "differs from expected, see actual/$1.diff: $(grep -E '^[-+][^-+]' "$OUT/actual/$1.diff" | head -4 | tr '\n' ' ')"
  fi
}

# kafka_find <topic> <jq-select> <out-file> : waits up to 30s for a matching record (rpk json).
kafka_find() {
  local topic=$1 sel=$2 out=$3 i
  for ((i = 0; i < 30; i++)); do
    timeout 15 docker exec "$BB_RP" rpk topic consume "$topic" -o :end -f json --pretty-print=false 2>/dev/null \
      | jq -c "select(.value | fromjson? | $sel)" 2>/dev/null | tail -1 > "$out"
    [ -s "$out" ] && return 0
    sleep 1
  done
  return 1
}
journal() { curl -s "$STUB_ADMIN/requests"; }
# outbound <url-regex> <out-file> [jq predicate on the parsed body]: newest matching recorded request.
outbound() {
  local pred=${3:-true}
  journal | jq -c --arg re "$1" "[.requests[] | select(.request.url | test(\$re))
    | select((.request.body | fromjson? // {}) | $pred)][0] // empty" > "$2"
  [ -s "$2" ]
}

log "image=$IMAGE jar=$JAR out=$OUT record=$RECORD"
bb_down
bb_infra_up || { fail "infra" "postgres/redpanda/wiremock did not start"; exit 1; }

# ---------------------------------------------------------------- start + boot metrics
T0=$(date +%s%N)
BB_EXTRA_ARGS=()
bb_svc_up "$IMAGE" "$JAR"
if wait_for 180 "service health" curl -sf "$SVC_URL/health"; then
  T1=$(date +%s%N)
  pass "boot" "healthy after $(( (T1 - T0) / 1000000 )) ms"
else
  fail "boot" "service never became healthy"; docker logs "$BB_SVC" 2>&1 | tail -40 >&2; exit 1
fi
started_line() { docker logs "$BB_SVC" 2>&1 | grep -oE 'Started PGRApp in [0-9.]+ seconds' | head -1; }
wait_for 60 "Started PGRApp log line" test -n "$(started_line)"
STARTED=$(started_line | grep -oE '[0-9.]+' | head -1)
JAVA_VERSION=$(docker exec "$BB_SVC" java -version 2>&1 | head -1)
{ echo "image=$IMAGE"; echo "mode=${JAR:+jar}${JAR:-image}"; echo "java=$JAVA_VERSION"; echo "spring_started_seconds=$STARTED";
  echo "wallclock_to_healthy_ms=$(( (T1 - T0) / 1000000 ))"; } > "$OUT/metrics.txt"

# ---------------------------------------------------------------- health + flyway
curl -s -o "$OUT/actual/health.json" -w '%{http_code}' "$SVC_URL/health" > "$OUT/actual/health.status"
check "health" "$(cat "$OUT/actual/health.json")" jqt "$OUT/actual/health.json" '.status == "UP"'
info "health-body" "$(jq -c . "$OUT/actual/health.json")"
if [ -z "$JAR" ]; then
  # The compose healthcheck runs this inside the container (docker-compose.deploy.yaml).
  check "image:wget-healthcheck" "wget inside the image failed" \
    docker exec "$BB_SVC" sh -c 'wget -qO- http://localhost:8280/pgr-services/health >/dev/null 2>&1'
fi

MIGRATIONS=$(ls "$(dirname "$BB_DIR")/src/main/resources/db/migration/main" | grep -c '^V.*\.sql$')
FW=$(psql_q -c "select count(*) filter (where success and version is not null and type = 'SQL'),
                       count(*) filter (where not success) from pgr_services_schema")
check "flyway:all-applied" "expected $MIGRATIONS successful SQL migrations, got (ok|failed)=$FW" \
  test "$FW" = "$MIGRATIONS|0"
MVS=$(psql_q -c "select string_agg(matviewname, ',' order by matviewname) from pg_matviews")
check "flyway:materialized-views" "got $MVS" test "$MVS" = \
  "complaint_events,complaint_facts,pgr_mv_dimension,pgr_mv_kpi,pgr_mv_monthly,pgr_mv_monthly_source"
TABLES=$(psql_q -c "select count(*) from information_schema.tables where table_schema='public' and table_name in
  ('eg_pgr_service_v2','eg_pgr_address_v2','eg_pgr_document_v2','eg_pgr_hrms_projection','complaint_open_state_daily',
   'eg_pgr_onboarding_signup','eg_pgr_onboarding_operation','eg_pgr_onboarding_workspace')")
check "flyway:tables" "found $TABLES of 8 pgr tables" test "$TABLES" = 8
psql_q < "$BB_DIR/sql/seed.sql" > /dev/null || fail "seed" "seed.sql failed"
# REOPEN is allowed only within the reopen window, so the resolved complaint was resolved an hour ago.
# The dashboard's avg_resolution_days is (lastmodifiedtime - createdtime) in days, so it depends on
# when the suite runs: the expected value is worked out here from the two timestamps.
SEED_CREATED_MS=1764570000000   # bb-svc-2's createdtime in sql/seed.sql
RESOLVED_MS=$(( $(date +%s) * 1000 - 3600000 ))
EXPECTED_RESOLUTION_DAYS=$(awk -v r="$RESOLVED_MS" -v c="$SEED_CREATED_MS" 'BEGIN { printf "%.1f", (r - c) / 86400000 }')
psql_q -c "update eg_pgr_service_v2 set lastmodifiedtime = $RESOLVED_MS where id = 'bb-svc-2'" > /dev/null

# ---------------------------------------------------------------- create, existing citizen
curl -s -X DELETE "$STUB_ADMIN/requests" > /dev/null
post create "/v2/request/_create" "$FIX/create-request.json"
check "create:http-200" "status $(status_of create): $(head -c 300 "$OUT/actual/create.json")" test "$(status_of create)" = 200
check "create:fields" "$(jq -c '.ServiceWrappers[0].service | {serviceRequestId, applicationStatus, accountId, additionalDetail}' "$OUT/actual/create.json" 2>/dev/null)" \
  jqt "$OUT/actual/create.json" '.ServiceWrappers[0].service as $s
    | $s.serviceRequestId == "PG-PGR-BB-IDGEN-0777" and $s.applicationStatus == "PENDINGFORASSIGNMENT"
    and $s.accountId == "11111111-1111-4111-8111-111111111111"
    and $s.additionalDetail == {"channel":"bb","department":"DEPT_1","serviceName":"Street light not working"}
    and ($s.auditDetails.createdTime | type == "number") and $s.address.geoLocation.latitude == 12.5
    and .ServiceWrappers[0].workflow.action == "APPLY" and .responseInfo.status == "successful"'
snapshot create-response "$OUT/actual/create.json"

# outbound calls made by create: URL, headers, body
# (spec = name|url-regex|body predicate; the user search is the one create makes, with a tenantId,
#  not the notification consumer's tenant-less bulk lookup)
for spec in "mdms|/egov-mdms-service/v1/_search|true" "boundary|/boundary-service/boundary/_search|true" \
            "user-search|/user/_search|.tenantId == \"pg\"" "idgen|/egov-idgen/id/_generate|true" \
            "wf-businessservice|/egov-wf/businessservice/_search|true" "wf-transition|/egov-wf/process/_transition|true"; do
  n=${spec%%|*}; rest=${spec#*|}; re=${rest%%|*}; pred=${rest#*|}
  if outbound "$re" "$OUT/actual/out-$n.json" "$pred"; then
    check "outbound:$n:headers" "$(jq -c '.request.headers' "$OUT/actual/out-$n.json")" jqt "$OUT/actual/out-$n.json" \
      '.request.method == "POST" and (.request.headers["Content-Type"] | test("^application/json"))
       and (.request.headers["Content-Length"] | tonumber) == (.request.body | utf8bytelength)
       and (.request.headers["Transfer-Encoding"] == null) and (.request.headers["x-correlation-id"] | length > 0)
       and (.request.headers["Accept"] | test("application/json"))'
    jq '{url: .request.url, body: (.request.body | fromjson)}' "$OUT/actual/out-$n.json" > "$OUT/actual/out-$n.body.json"
    snapshot "outbound-$n" "$OUT/actual/out-$n.body.json"
  else
    fail "outbound:$n" "no request to $re"
  fi
done
check "outbound:idgen:body" "$(jq -c '.body' "$OUT/actual/out-idgen.body.json" 2>/dev/null)" jqt "$OUT/actual/out-idgen.body.json" \
  '.body.idRequests == [{"idName":"pgr.servicerequestid","tenantId":"pg.citya","format":"PB-PGR-[cy:yyyy-MM-dd]-[SEQ_EG_PGR_ID]"}]
   and .body.RequestInfo.authToken == "bb-token" and .body.RequestInfo.userInfo.uuid == "11111111-1111-4111-8111-111111111111"'
check "outbound:wf-transition:body" "$(jq -c '.body.ProcessInstances' "$OUT/actual/out-wf-transition.body.json" 2>/dev/null)" \
  jqt "$OUT/actual/out-wf-transition.body.json" \
  '.body.ProcessInstances[0] | .businessId == "PG-PGR-BB-IDGEN-0777" and .action == "APPLY" and .businessService == "PGR"
   and .tenantId == "pg.citya"'
# A citizen files for themself: accountId is their uuid, and the citizen is looked up by that uuid.
check "outbound:user-search:body" "$(jq -c '.body | del(.RequestInfo)' "$OUT/actual/out-user-search.body.json" 2>/dev/null)" \
  jqt "$OUT/actual/out-user-search.body.json" \
  '.body.uuid == ["11111111-1111-4111-8111-111111111111"] and .body.tenantId == "pg" and .body.userType == "CITIZEN"
   and .body.active == true'

# Kafka: persister + inbox topics, and the domain event the notification consumer derives
for t in save-pgr-request inbox-pgr-events; do
  if kafka_find "$t" '.service.serviceRequestId == "PG-PGR-BB-IDGEN-0777"' "$OUT/actual/kafka-$t.json"; then
    check "kafka:$t:type-header" "$(jq -c '.headers' "$OUT/actual/kafka-$t.json")" jqt "$OUT/actual/kafka-$t.json" \
      '[.headers[] | select(.key == "__TypeId__")][0].value == "org.egov.pgr.web.models.ServiceRequest"'
    jq '.value | fromjson' "$OUT/actual/kafka-$t.json" > "$OUT/actual/kafka-$t.value.json"
    snapshot "kafka-$t" "$OUT/actual/kafka-$t.value.json"
  else
    fail "kafka:$t" "no message for PG-PGR-BB-IDGEN-0777"
  fi
done
if kafka_find complaints.domain.events '.entityId == "PG-PGR-BB-IDGEN-0777"' "$OUT/actual/kafka-domain-create.json"; then
  jq '.value | fromjson' "$OUT/actual/kafka-domain-create.json" > "$OUT/actual/kafka-domain-create.value.json"
  check "consumer:notification->domain-event" "$(head -c 300 "$OUT/actual/kafka-domain-create.value.json")" \
    jqt "$OUT/actual/kafka-domain-create.value.json" \
    '.kind == "THIN" and .eventName == "COMPLAINTS.WORKFLOW.APPLY.PENDINGFORASSIGNMENT" and .tenantId == "pg.citya"
     and .actors.citizen.userId == "11111111-1111-4111-8111-111111111111"'
  snapshot kafka-domain-event-create "$OUT/actual/kafka-domain-create.value.json"
else
  fail "consumer:notification->domain-event" "no complaints.domain.events record for PG-PGR-BB-IDGEN-0777"
fi

# ---------------------------------------------------------------- an employee files for a new citizen (user create)
curl -s -X DELETE "$STUB_ADMIN/requests" > /dev/null
post create-new-citizen "/v2/request/_create" "$FIX/create-request-new-citizen.json"
check "create-new-citizen:http-200" "status $(status_of create-new-citizen) $(head -c 300 "$OUT/actual/create-new-citizen.json")" \
  test "$(status_of create-new-citizen)" = 200
check "create-new-citizen:accountId" "$(jq -c '.ServiceWrappers[0].service.accountId' "$OUT/actual/create-new-citizen.json" 2>/dev/null)" \
  jqt "$OUT/actual/create-new-citizen.json" '.ServiceWrappers[0].service.accountId == "22222222-2222-4222-8222-222222222222"'
snapshot create-new-citizen-response "$OUT/actual/create-new-citizen.json"
if outbound "/user/_search" "$OUT/actual/out-user-search-mobile.json" '.userName == "8888008888"'; then
  check "outbound:user-search-by-mobile:body" "$(jq -c '.request.body | fromjson | del(.RequestInfo)' "$OUT/actual/out-user-search-mobile.json")" \
    jqt "$OUT/actual/out-user-search-mobile.json" \
    '.request.body | fromjson | .tenantId == "pg" and .userType == "CITIZEN" and .RequestInfo.userInfo.type == "EMPLOYEE"'
else
  fail "outbound:user-search-by-mobile" "no user search by userName 8888008888"
fi
if outbound "/user/users/_createnovalidate" "$OUT/actual/out-user-create.json"; then
  jq '{url: .request.url, body: (.request.body | fromjson)}' "$OUT/actual/out-user-create.json" > "$OUT/actual/out-user-create.body.json"
  check "outbound:user-create:body" "$(jq -c '.body.user' "$OUT/actual/out-user-create.body.json")" jqt "$OUT/actual/out-user-create.body.json" \
    '.body.user.mobileNumber == "8888008888" and .body.user.userName == "8888008888" and .body.user.type == "CITIZEN"
     and .body.user.tenantId == "pg" and (.body.user.roles | map(.code) | index("CITIZEN") != null)'
  snapshot outbound-user-create "$OUT/actual/out-user-create.body.json"
else
  fail "outbound:user-create" "no call to _createnovalidate"
fi

# ---------------------------------------------------------------- validation and error bodies
expect_error() { # expect_error <name> <http-status> <error-code> <path> <body-file> [content-type]
  local name=$1 code=$3
  post "$name" "$4" "$5" "${6:-application/json}"
  check "$name" "status $(status_of "$name") body $(head -c 300 "$OUT/actual/$name.json")" \
    jqt "$OUT/actual/$name.json" "(.Errors[0].code == \"$code\" or .Errors[0].id == \"$code\") and $(status_of "$name") == $2"
  snapshot "error-${name#error:}" "$OUT/actual/$name.json"
}
TMP="$OUT/tmp"; mkdir -p "$TMP"
jq 'del(.service.tenantId)' "$FIX/create-request.json" > "$TMP/no-tenant.json"
jq '.service.description = "<script>alert(1)</script>"' "$FIX/create-request.json" > "$TMP/script.json"
jq '.service.rating = 9' "$FIX/create-request.json" > "$TMP/rating.json"
printf '{"RequestInfo": {"apiId": ' > "$TMP/truncated.json"
printf '{"RequestInfo": {"ts": "not-a-number"}}' > "$TMP/wrong-type.json"
printf 'plain text' > "$TMP/plain.txt"
expect_error "error:missing-tenant" 400 "NotNull.serviceRequest.service.tenantId" "/v2/request/_create" "$TMP/no-tenant.json"
expect_error "error:safehtml" 400 "SafeHtml.serviceRequest.service.description" "/v2/request/_create" "$TMP/script.json"
expect_error "error:rating-max" 400 "Max.serviceRequest.service.rating" "/v2/request/_create" "$TMP/rating.json"
expect_error "error:truncated-json" 400 "JsonMappingException" "/v2/request/_create" "$TMP/truncated.json"
expect_error "error:wrong-json-type" 400 "JsonMappingException" "/v2/request/_count?tenantId=pg.citya" "$TMP/wrong-type.json"
expect_error "error:media-type" 400 "UnsupportedMediaType" "/v2/request/_create" "$TMP/plain.txt" "text/plain"
expect_error "error:query-type-mismatch" 400 "typeMismatch.requestSearchCriteria.limit" \
  "/v2/request/_search?tenantId=pg.citya&limit=abc" "$FIX/citizen-requestinfo.json"
expect_error "error:unknown-path" 400 "NoResourceFoundException" "/v2/no-such-endpoint" "$FIX/citizen-requestinfo.json"
expect_error "error:inbox-visibility-off" 400 "PGR_VISIBILITY_DISABLED" \
  "/v2/request/inbox/_search?tenantId=pg.citya&scope=TEAM" "$FIX/employee-requestinfo.json"

# ---------------------------------------------------------------- search / count / plainsearch
post search-citizen "/v2/request/_search?tenantId=pg.citya&serviceRequestId=PG-PGR-BB-0001" "$FIX/citizen-requestinfo.json"
check "search:citizen" "$(head -c 300 "$OUT/actual/search-citizen.json")" jqt "$OUT/actual/search-citizen.json" \
  '(.ServiceWrappers | length) == 1 and .ServiceWrappers[0].service.serviceRequestId == "PG-PGR-BB-0001"
   and .ServiceWrappers[0].service.address.additionDetails == {"note":"seeded"}
   and .ServiceWrappers[0].service.address.geoLocation.latitude == 12.5
   and .ServiceWrappers[0].service.citizen.name == "Bb Citizen" and .ServiceWrappers[0].workflow.action == "APPLY"
   and .complaintTypes == 13'
snapshot search-citizen "$OUT/actual/search-citizen.json"
post search-employee "/v2/request/_search?tenantId=pg.citya&sortBy=serviceRequestId&sortOrder=ASC" "$FIX/employee-requestinfo.json"
check "search:employee-sorted" "$(jq -c '[.ServiceWrappers[]?.service.serviceRequestId]' "$OUT/actual/search-employee.json")" \
  jqt "$OUT/actual/search-employee.json" '[.ServiceWrappers[].service.serviceRequestId] == ["PG-PGR-BB-0001","PG-PGR-BB-0002"]'
snapshot search-employee "$OUT/actual/search-employee.json"
post count "/v2/request/_count?tenantId=pg.citya" "$FIX/citizen-requestinfo.json"
check "count" "$(cat "$OUT/actual/count.json")" jqt "$OUT/actual/count.json" '.count == 2 and .ResponseInfo.status == "successful"'
jq '{requestinfo: .RequestInfo}' "$FIX/citizen-requestinfo.json" > "$TMP/lower-case-key.json"
post count-case-insensitive "/v2/request/_count?tenantId=pg.citya" "$TMP/lower-case-key.json"
check "json:case-insensitive-keys" "$(cat "$OUT/actual/count-case-insensitive.json")" \
  jqt "$OUT/actual/count-case-insensitive.json" '.count == 2'
post plainsearch "/v2/request/_plainsearch?tenantIds=pg.citya&limit=10" "$FIX/citizen-requestinfo.json"
check "plainsearch" "$(head -c 300 "$OUT/actual/plainsearch.json")" jqt "$OUT/actual/plainsearch.json" \
  '(.ServiceWrappers | map(.service.serviceRequestId) | sort) == ["PG-PGR-BB-0001","PG-PGR-BB-0002"]'
snapshot plainsearch "$OUT/actual/plainsearch.json"

# ---------------------------------------------------------------- update (citizen reopens)
post search-resolved "/v2/request/_search?tenantId=pg.citya&serviceRequestId=PG-PGR-BB-0002" "$FIX/citizen-requestinfo.json"
jq -s '{service: .[0].ServiceWrappers[0].service, workflow: {action: "REOPEN", comments: "still broken"},
        RequestInfo: .[1].RequestInfo}' "$OUT/actual/search-resolved.json" "$FIX/citizen-requestinfo.json" > "$TMP/reopen.json"
curl -s -X DELETE "$STUB_ADMIN/requests" > /dev/null
post update-reopen "/v2/request/_update" "$TMP/reopen.json"
check "update:http-200" "status $(status_of update-reopen) $(head -c 300 "$OUT/actual/update-reopen.json")" \
  test "$(status_of update-reopen)" = 200
check "update:fields" "$(jq -c '.ServiceWrappers[0] | {s: .service.applicationStatus, w: .workflow}' "$OUT/actual/update-reopen.json" 2>/dev/null)" \
  jqt "$OUT/actual/update-reopen.json" '.ServiceWrappers[0].service.applicationStatus == "PENDINGFORASSIGNMENT"
    and .ServiceWrappers[0].workflow.action == "REOPEN" and .ServiceWrappers[0].service.rating == 4'
snapshot update-response "$OUT/actual/update-reopen.json"
if outbound "/egov-wf/process/_transition" "$OUT/actual/out-wf-reopen.json"; then
  check "outbound:wf-transition-reopen" "$(jq -c '.request.body | fromjson | .ProcessInstances[0] | {action, businessId, comment}' "$OUT/actual/out-wf-reopen.json")" \
    jqt "$OUT/actual/out-wf-reopen.json" '.request.body | fromjson | .ProcessInstances[0]
      | .action == "REOPEN" and .businessId == "PG-PGR-BB-0002" and .comment == "still broken"'
else
  fail "outbound:wf-transition-reopen" "no workflow transition for the reopen"
fi
if kafka_find update-pgr-request '.service.serviceRequestId == "PG-PGR-BB-0002"' "$OUT/actual/kafka-update.json"; then
  jq '.value | fromjson' "$OUT/actual/kafka-update.json" > "$OUT/actual/kafka-update.value.json"
  pass "kafka:update-pgr-request"
  snapshot kafka-update-pgr-request "$OUT/actual/kafka-update.value.json"
else
  fail "kafka:update-pgr-request" "no message for PG-PGR-BB-0002"
fi

# ---------------------------------------------------------------- employee context (HRMS via RestTemplate -> JsonNode)
post employee-context "/v2/employee/_context?tenantId=pg.citya" "$FIX/employee-requestinfo.json"
check "employee-context" "$(cat "$OUT/actual/employee-context.json")" jqt "$OUT/actual/employee-context.json" \
  '.WorkingContext.available == true and .WorkingContext.departments == [{"code":"DEPT_1"}]
   and .WorkingContext.hasReportingTo == true and .WorkingContext.roleContexts == ["RESOLVER"]'
snapshot employee-context "$OUT/actual/employee-context.json"

# ---------------------------------------------------------------- HRMS projection consumer -> DB row
# Snappy-compressed on purpose (rpk's default, made explicit): Kafka's snappy codec loads a glibc-linked
# native library, which the Alpine runtime image can only load with gcompat installed. Without it the
# consumer cannot decompress the record and retries it forever.
jq -c . "$FIX/hrms-employee-event.json" | docker exec -i "$BB_RP" rpk topic produce save-hrms-employee --compression snappy > /dev/null
ROW=""
for ((i = 0; i < 30; i++)); do
  ROW=$(psql_q -c "select uuid||'|'||tenantid||'|'||reporting_to||'|'||department||'|'||active
                   from eg_pgr_hrms_projection where uuid = '33333333-3333-4333-8333-333333333333'")
  [ -n "$ROW" ] && break; sleep 1
done
check "consumer:hrms-projection" "row=$ROW" test "$ROW" = \
  "33333333-3333-4333-8333-333333333333|pg.citya|44444444-4444-4444-8444-444444444444|DEPT_1|true"

# ---------------------------------------------------------------- scheduled dashboard refresh -> MVs + snapshot table
GRAINS=""
for ((i = 0; i < 40; i++)); do
  GRAINS=$(psql_q -c "select (select count(*) from complaint_events)||'|'||(select count(*) from complaint_facts)
                      ||'|'||(select count(*) from complaint_open_state_daily where service_request_id = 'PG-PGR-BB-0001')")
  [ "$GRAINS" = "2|2|1" ] && break; sleep 1
done
check "scheduler:dashboard-refresh" "events|facts|open-snapshot = $GRAINS (want 2|2|1)" test "$GRAINS" = "2|2|1"
curl -s -D "$OUT/actual/dashboard.headers" -o "$OUT/actual/dashboard.json" "$SVC_URL/v2/dashboard?tenantId=pg.citya"
check "dashboard:cache-control" "$(grep -i '^cache-control' "$OUT/actual/dashboard.headers" | tr -d '\r')" \
  grep -qi '^cache-control: max-age=60, public' "$OUT/actual/dashboard.headers"
check "dashboard:kpi" "$(jq -c '.kpi' "$OUT/actual/dashboard.json")" jqt "$OUT/actual/dashboard.json" \
  '.kpi.total == 2 and .kpi.closed == 1 and .kpi.unique_citizens == 1'
check "dashboard:avg-resolution-days" "expected $EXPECTED_RESOLUTION_DAYS everywhere (created $SEED_CREATED_MS, resolved $RESOLVED_MS)" \
  jqt "$OUT/actual/dashboard.json" "[.. | objects | select(has(\"avg_resolution_days\")) | .avg_resolution_days
    | select(. != null)] | length == 6 and all(. == $EXPECTED_RESOLUTION_DAYS)"
# The snapshot gets a placeholder only where the value is the expected one; any other number stays.
jq --argjson d "$EXPECTED_RESOLUTION_DAYS" 'walk(if type == "object" and .avg_resolution_days == $d
  then .avg_resolution_days = "<days-from-created-to-resolved>" else . end)' "$OUT/actual/dashboard.json" \
  > "$OUT/actual/dashboard.stable.json"
snapshot dashboard "$OUT/actual/dashboard.stable.json"

# ---------------------------------------------------------------- RSS after the workload
RSS=$(docker exec "$BB_SVC" sh -c 'grep VmRSS /proc/1/status' 2>/dev/null | awk '{print $2}')
echo "rss_kb_after_suite=$RSS" >> "$OUT/metrics.txt"
docker stats --no-stream --format 'container_mem_usage={{.MemUsage}}' "$BB_SVC" >> "$OUT/metrics.txt" 2>/dev/null
ERRS=$(docker logs "$BB_SVC" 2>&1 | grep -cE ' ERROR ')
info "service-log-error-lines" "$ERRS ERROR lines in svc.log"

{ echo "pass=$PASS"; echo "fail=$FAIL"; echo "info=$INFO"; echo "total_checks=$((PASS + FAIL))"; } > "$OUT/summary.txt"
cat "$OUT/metrics.txt" "$OUT/summary.txt" >&2
[ "$FAIL" = 0 ]
