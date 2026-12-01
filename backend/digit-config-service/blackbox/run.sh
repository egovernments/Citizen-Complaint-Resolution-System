#!/bin/bash
# Black-box suite for digit-config-service. See README.md.
#
#   run.sh <jdk-image> <jar-path> [out-dir]      the jar inside <jdk-image> (java -jar)
#   run.sh --image <service-image> [out-dir]     the built service image, with its own start.sh
#
# Starts postgres, a WireMock stub for MDMS v2 + egov-enc-service, and the service, then
# drives the HTTP API with curl and checks responses, rows in postgres and the requests the
# service sent to the stub. Nothing here depends on the Java or Spring version under test.
set -uo pipefail

if [ $# -lt 2 ]; then
  echo "usage: $0 <jdk-image> <jar-path> [out-dir] | $0 --image <service-image> [out-dir]" >&2
  exit 2
fi
if [ "$1" = "--image" ]; then
  IMAGE=$2; JAR=""
else
  IMAGE=$1
  JAR=$(realpath "$2")
  [ -f "$JAR" ] || { echo "jar not found: $JAR" >&2; exit 2; }
fi
OUT_ARG=${3:-./blackbox-out}
mkdir -p "$OUT_ARG/resp" || exit 2
OUT=$(cd "$OUT_ARG" && pwd)
HERE=$(cd "$(dirname "$0")" && pwd)

PFX=${BB_PREFIX:-cfg-bb}
NET=$PFX-net
PG=$PFX-pg
STUB=$PFX-stub
SVC=$PFX-svc
SVC_PORT=${BB_SVC_PORT:-41310}
STUB_PORT=${BB_STUB_PORT:-41311}
PG_IMAGE=${BB_PG_IMAGE:-postgres:15-alpine}
STUB_IMAGE=${BB_STUB_IMAGE:-wiremock/wiremock:3.13.1}
JAVA_OPTS=${BB_JAVA_OPTS:--Xms128m -Xmx384m}
# Extra `docker run` arguments for the service container only (e.g. mounting a Java agent).
read -r -a EXTRA_DOCKER_ARGS <<< "${BB_DOCKER_ARGS:-}"
BASE=http://127.0.0.1:$SVC_PORT/config-service
ADMIN=http://127.0.0.1:$STUB_PORT/__admin
MDMS=/mdms-v2/schema/v1/_search
ENC=/egov-enc-service/crypto/v1/_encrypt
DEC=/egov-enc-service/crypto/v1/_decrypt

CHECKS=$OUT/checks.tsv
SUMMARY=$OUT/summary.txt
: > "$CHECKS"
PASS=0
FAIL=0
N=0
PHASE=-

cleanup() {
  docker rm -f "$SVC" "$STUB" "$PG" >/dev/null 2>&1
  docker network rm "$NET" >/dev/null 2>&1
  return 0
}
trap cleanup EXIT
cleanup

# ------------------------------------------------------------------ check helpers
record() { # PASS|FAIL name detail
  printf '%s\t%s\t%s\t%s\n' "$1" "$PHASE" "$2" "$3" >> "$CHECKS"
  if [ "$1" = PASS ]; then PASS=$((PASS + 1)); else FAIL=$((FAIL + 1)); echo "FAIL [$PHASE] $2: $3" >&2; fi
}
eq() { # name actual expected
  if [ "$2" == "$3" ]; then record PASS "$1" ""; else record FAIL "$1" "expected [$3] got [$2]"; fi
}
ok() { # name command...
  local name=$1
  shift
  if "$@" >/dev/null 2>&1; then record PASS "$name" ""; else record FAIL "$name" "false: $*"; fi
}

# ------------------------------------------------------------------ http helpers
# call METHOD PATH [BODY] [CONTENT-TYPE]  -> sets ST (status) and RB (response body file)
call() {
  N=$((N + 1))
  RB=$OUT/resp/$(printf '%03d' "$N").json
  local method=$1 path=$2 body=${3-} ctype=${4:-application/json}
  if [ -n "$body" ]; then
    printf '%s %s\n%s\n' "$method" "$path" "$body" > "$OUT/resp/$(printf '%03d' "$N").req"
    ST=$(curl -s -o "$RB" -w '%{http_code}' -X "$method" -H "Content-Type: $ctype" --data-binary "$body" "$BASE$path")
  else
    printf '%s %s\n' "$method" "$path" > "$OUT/resp/$(printf '%03d' "$N").req"
    ST=$(curl -s -o "$RB" -w '%{http_code}' -X "$method" "$BASE$path")
  fi
}
post() { call POST "$@"; }
j() { jq -r "$1" "$RB" 2>/dev/null; }
jc() { jq -cS "$1" "$RB" 2>/dev/null; }
norm() { jq -cS . <<< "$1"; }

sql() { docker exec -i "$PG" psql -U postgres -d configdb -AtX -v ON_ERROR_STOP=1 -c "$1" 2>&1; }

stub_reqs() { # path -> JSON array of logged requests to that path, oldest first
  curl -s -X POST "$ADMIN/requests/find" -H 'Content-Type: application/json' \
    -d "{\"method\":\"POST\",\"url\":\"$1\"}" | jq -c '.requests | sort_by(.loggedDate)'
}
stub_count() { stub_reqs "$1" | jq 'length'; }
stub_last_body() { stub_reqs "$1" | jq -cS '.[-1].body | fromjson'; }
stub_last_header() { stub_reqs "$1" | jq -r --arg h "$2" '.[-1].headers | to_entries[] | select(.key | ascii_downcase == $h) | .value | if type == "array" then .[0] else . end'; }

RI_CREATOR='{"apiId":"bb","ver":"1.0","ts":1700000000000,"msgId":"bb-1","authToken":"t","userInfo":{"uuid":"bb-user","type":"EMPLOYEE","roles":[{"code":"SUPERUSER"}]}}'
RI_EDITOR='{"apiId":"bb","msgId":"bb-2","userInfo":{"uuid":"bb-editor"}}'

create() { # schemaCode tenantId data [requestInfo]
  post "/config/v1/_create/$1" "{\"RequestInfo\":${4:-$RI_CREATOR},\"configData\":{\"tenantId\":\"$2\",\"data\":$3}}"
}
search() { post /config/v1/_search "{\"RequestInfo\":{},\"criteria\":$1}"; }
resolve() { # schemaCode tenantId [criteria]
  local c=""
  [ -n "${3-}" ] && c=",\"criteria\":$3"
  post /config/v1/_resolve "{\"RequestInfo\":{},\"resolveRequest\":{\"schemaCode\":\"$1\",\"tenantId\":\"$2\"$c}}"
}
error_shape() { # name status code [message]
  eq "$1: http status" "$ST" "$2"
  eq "$1: error code" "$(j '.Errors[0].code')" "$3"
  eq "$1: error body keys" "$(jc 'keys')" '["Errors","ResponseInfo"]'
  eq "$1: error entry keys" "$(jc '.Errors[0] | keys')" '["code","description","message"]'
  eq "$1: ResponseInfo.status" "$(j '.ResponseInfo.status')" "failed"
  eq "$1: ResponseInfo.ts is a number" "$(j '.ResponseInfo.ts | type')" "number"
  if [ -n "${4-}" ]; then eq "$1: error message" "$(j '.Errors[0].message')" "$4"; fi
}

# ------------------------------------------------------------------ service lifecycle
start_service() { # phase-label encryption-enabled
  local t0 t1 i code
  t0=$(date +%s%3N)
  # Jar mode: `java -jar` on the mounted jar. Image mode: the image's own start.sh, which takes
  # the heap from JAVA_OPTS.
  local mode=(-v "$JAR:/opt/app/app.jar:ro") cmd=("$IMAGE" java $JAVA_OPTS -jar /opt/app/app.jar)
  [ -n "$JAR" ] || { mode=(-e "JAVA_OPTS=$JAVA_OPTS"); cmd=("$IMAGE"); }
  docker run -d --name "$SVC" --network "$NET" --memory 1g -p "127.0.0.1:$SVC_PORT:8080" \
    "${mode[@]}" \
    -e SPRING_DATASOURCE_URL="jdbc:postgresql://$PG:5432/configdb" \
    -e SPRING_DATASOURCE_USERNAME=postgres -e SPRING_DATASOURCE_PASSWORD=bbpass \
    -e SPRING_FLYWAY_URL="jdbc:postgresql://$PG:5432/configdb" \
    -e SPRING_FLYWAY_USER=postgres -e SPRING_FLYWAY_PASSWORD=bbpass \
    -e MDMS_V2_HOST="http://$STUB:8080" -e MDMS_V2_SCHEMA_SEARCH_PATH="$MDMS" \
    -e MDMS_V2_VALIDATION_ENABLED=true \
    -e EGOV_ENC_HOST="http://$STUB:8080" -e EGOV_ENC_ENCRYPT_ENDPOINT="$ENC" -e EGOV_ENC_DECRYPT_ENDPOINT="$DEC" \
    -e ENCRYPTION_SERVICE_ENABLED="$2" -e STATE_LEVEL_TENANT_ID=pg \
    -e CONFIG_DEFAULT_OFFSET=0 -e CONFIG_DEFAULT_LIMIT=100 \
    "${EXTRA_DOCKER_ARGS[@]}" \
    "${cmd[@]}" > /dev/null
  code=000
  for i in $(seq 1 360); do
    code=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/health")
    [ "$code" = 200 ] && break
    [ "$(docker inspect -f '{{.State.Running}}' "$SVC" 2>/dev/null)" = true ] || break
    sleep 0.5
  done
  t1=$(date +%s%3N)
  eq "service starts and /health answers 200" "$code" 200
  STARTUP_MS=$((t1 - t0))
  SPRING_STARTED=$(docker logs "$SVC" 2>&1 | grep -o 'Started ConfigServiceApplication in [0-9.]* seconds' | grep -o '[0-9.]*' | head -1)
  RSS_IDLE_KB=$(docker exec "$SVC" sh -c "grep VmRSS /proc/1/status" 2>/dev/null | awk '{print $2}')
  echo "[$1] startup ${STARTUP_MS} ms to first 200 on /health; Spring reports ${SPRING_STARTED:-?} s; RSS after start ${RSS_IDLE_KB:-?} kB"
  printf '%s\tstartup_ms=%s\tspring_started_s=%s\trss_after_start_kb=%s\n' "$1" "$STARTUP_MS" "${SPRING_STARTED:-?}" "${RSS_IDLE_KB:-?}" >> "$OUT/metrics.tsv"
  [ "$code" = 200 ]
}
stop_service() { # phase-label
  local rss
  rss=$(docker exec "$SVC" sh -c "grep VmRSS /proc/1/status" 2>/dev/null | awk '{print $2}')
  printf '%s\trss_after_suite_kb=%s\tmem_usage=%s\n' "$1" "${rss:-?}" \
    "$(docker stats --no-stream --format '{{.MemUsage}}' "$SVC" 2>/dev/null)" >> "$OUT/metrics.tsv"
  echo "[$1] RSS after the phase's checks ${rss:-?} kB"
  docker stop -t 20 "$SVC" > /dev/null 2>&1
  docker logs "$SVC" > "$OUT/service-$1.log" 2>&1
  docker rm -f "$SVC" > /dev/null 2>&1
}

# ------------------------------------------------------------------ infrastructure
: > "$OUT/metrics.tsv"
if [ -n "$JAR" ]; then
  echo "image=$IMAGE jar=$JAR sha256=$(sha256sum "$JAR" | cut -c1-16)" | tee "$OUT/run-info.txt"
else
  echo "image=$IMAGE (service image, start.sh) id=$(docker image inspect -f '{{.Id}}' "$IMAGE" | cut -c8-23)" | tee "$OUT/run-info.txt"
fi
docker network create "$NET" > /dev/null || exit 3
docker run -d --name "$PG" --network "$NET" --memory 512m \
  -e POSTGRES_PASSWORD=bbpass -e POSTGRES_DB=configdb "$PG_IMAGE" > /dev/null || exit 3
docker run -d --name "$STUB" --network "$NET" --memory 256m -p "127.0.0.1:$STUB_PORT:8080" \
  -e JAVA_OPTS="-Xmx128m" -v "$HERE/stubs:/home/wiremock:ro" "$STUB_IMAGE" --disable-banner > /dev/null || exit 3
for i in $(seq 1 120); do
  docker exec "$PG" pg_isready -h 127.0.0.1 -U postgres -d configdb > /dev/null 2>&1 && break
  sleep 0.5
done
for i in $(seq 1 120); do
  [ "$(curl -s -o /dev/null -w '%{http_code}' "$ADMIN/mappings")" = 200 ] && break
  sleep 0.5
done
PHASE=infra
ok "postgres is ready" docker exec "$PG" pg_isready -h 127.0.0.1 -U postgres -d configdb
eq "stub has its mappings loaded" "$(curl -s "$ADMIN/mappings" | jq '.meta.total')" 13

# ================================================================== phase A
# Compose-like settings: MDMS validation on, encryption off, fresh database.
PHASE=A
if ! start_service A false; then
  docker logs "$SVC" > "$OUT/service-A.log" 2>&1
  echo "service did not start; see $OUT/service-A.log" >&2
fi

call GET /health
eq "health status UP" "$(j .status)" UP
# Spring Boot 4 adds "groups":["liveness","readiness"] unless the probes are off (they are, off Kubernetes).
eq "health body is exactly the status" "$(jc .)" '{"status":"UP"}'
if [ -z "$JAR" ]; then
  # The image's healthcheck tool, as the compose stack and the Ansible deploy use it.
  ok "image: wget inside the container reaches /health" docker exec "$SVC" wget -qO- http://127.0.0.1:8080/config-service/health
fi

# --- Flyway applied the real migration to postgres
eq "flyway history: migration applied" \
  "$(sql "SELECT version||'|'||success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")" \
  "20260302000000|true"
FLYWAY_ROWS=$(sql "SELECT count(*) FROM flyway_schema_history")
eq "flyway history: one row" "$FLYWAY_ROWS" 1
eq "eg_config_data columns" \
  "$(sql "SELECT string_agg(column_name||':'||data_type||':'||is_nullable, ',' ORDER BY ordinal_position) FROM information_schema.columns WHERE table_name='eg_config_data'")" \
  "id:character varying:NO,tenantid:character varying:NO,uniqueidentifier:character varying:NO,schemacode:character varying:NO,data:jsonb:NO,isactive:boolean:NO,createdby:character varying:YES,lastmodifiedby:character varying:YES,createdtime:bigint:YES,lastmodifiedtime:bigint:YES"
eq "eg_config_data indexes" \
  "$(sql "SELECT string_agg(indexname, ',' ORDER BY indexname) FROM pg_indexes WHERE tablename='eg_config_data'")" \
  "idx_eg_config_data_data_gin,idx_eg_config_data_isactive,idx_eg_config_data_schemacode,idx_eg_config_data_tenantid,idx_eg_config_data_uniqueidentifier,pk_eg_config_data,uk_eg_config_data"

# --- create, schema-validated through MDMS
TB_CITY='{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"WHATSAPP","templateId":"tpl-city","locale":"en_IN","contentSid":"HX1","paramOrder":["complaintNo","status"],"requiredVars":["complaintNo"],"meta":{"region":"north"}}'
MDMS_BEFORE=$(stub_count "$MDMS")
create TemplateBinding pg.citya "$TB_CITY"
eq "create: 201" "$ST" 201
eq "create: response keys" "$(jc 'keys')" '["ResponseInfo","configData","pagination"]'
eq "create: pagination is an explicit null" "$(jc '.pagination')" null
eq "create: ResponseInfo keys" "$(jc '.ResponseInfo | keys')" '["apiId","msgId","resMsgId","status","ts","ver"]'
eq "create: ResponseInfo echoes apiId/ver/msgId" "$(j '[.ResponseInfo.apiId,.ResponseInfo.ver,.ResponseInfo.msgId,.ResponseInfo.resMsgId] | join("|")')" "bb|1.0|bb-1|bb-1"
eq "create: ResponseInfo.status" "$(j .ResponseInfo.status)" successful
eq "create: ResponseInfo.ts is a number" "$(j '.ResponseInfo.ts | type')" number
eq "create: configData is a one-element array" "$(j '.configData | length')" 1
eq "create: configData keys" "$(jc '.configData[0] | keys')" '["auditDetails","data","id","isActive","schemaCode","tenantId","uniqueIdentifier"]'
eq "create: id is a UUID" "$(j '.configData[0].id | test("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")')" true
eq "create: unique identifier from x-unique" "$(j .configData[0].uniqueIdentifier)" "COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN"
eq "create: schemaCode from path, tenant, isActive default" "$(j '[.configData[0].schemaCode,.configData[0].tenantId,(.configData[0].isActive|tostring)] | join("|")')" "TemplateBinding|pg.citya|true"
eq "create: auditDetails keys" "$(jc '.configData[0].auditDetails | keys')" '["createdBy","createdTime","lastModifiedBy","lastModifiedTime"]'
eq "create: audit user from RequestInfo.userInfo.uuid" "$(j '.configData[0].auditDetails | [.createdBy,.lastModifiedBy] | join("|")')" "bb-user|bb-user"
eq "create: audit times are numbers" "$(j '.configData[0].auditDetails | [(.createdTime|type),(.lastModifiedTime|type)] | join("|")')" "number|number"
eq "create: data echoed unchanged" "$(jc '.configData[0].data')" "$(norm "$TB_CITY")"
ID_CITY=$(j .configData[0].id)
eq "create: row stored" \
  "$(sql "SELECT tenantid||'|'||schemacode||'|'||uniqueidentifier||'|'||isactive||'|'||createdby||'|'||lastmodifiedby FROM eg_config_data WHERE id='$ID_CITY'")" \
  "pg.citya|TemplateBinding|COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN|true|bb-user|bb-user"
eq "create: stored jsonb equals request data" "$(sql "SELECT data = '$TB_CITY'::jsonb FROM eg_config_data WHERE id='$ID_CITY'")" t
eq "create: stored times are now and equal" \
  "$(sql "SELECT createdtime = lastmodifiedtime AND abs(createdtime - (extract(epoch FROM now())*1000)::bigint) < 120000 FROM eg_config_data WHERE id='$ID_CITY'")" t
eq "create: one MDMS schema call" "$(( $(stub_count "$MDMS") - MDMS_BEFORE ))" 1
eq "MDMS request body (state tenant, code list)" "$(stub_last_body "$MDMS")" \
  '{"RequestInfo":{},"SchemaDefCriteria":{"codes":["TemplateBinding"],"tenantId":"pg"}}'
eq "MDMS request Content-Type" "$(stub_last_header "$MDMS" content-type | cut -d';' -f1)" application/json
ok "MDMS request Accept includes application/json" grep -q 'application/json' <<< "$(stub_last_header "$MDMS" accept)"

# --- duplicates and schema errors
create TemplateBinding pg.citya "$TB_CITY"
error_shape "duplicate" 400 DUPLICATE_RECORD \
  "Record already exists for schemaCode=TemplateBinding uniqueIdentifier=COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN tenantId=pg.citya"
eq "duplicate: still one row" "$(sql "SELECT count(*) FROM eg_config_data WHERE tenantid='pg.citya' AND uniqueidentifier='COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN'")" 1
ROWS=$(sql "SELECT count(*) FROM eg_config_data")
create TemplateBinding pg.citya '{"eventName":"E","channel":"SMS","locale":"en_IN"}'
error_shape "schema: missing required key" 400 INVALID_DATA "required key [templateId] not found"
eq "schema: missing required key, one error" "$(j '.Errors | length')" 1
create TemplateBinding pg.citya '{"eventName":"E","channel":"SMS","locale":"english"}'
eq "schema: two violations, keyword codes" "$(jc '[.Errors[].code] | sort')" '["INVALID_DATA_PATTERN","INVALID_DATA_REQUIRED"]'
eq "schema: two violations, pattern message" "$(j '.Errors[] | select(.code=="INVALID_DATA_PATTERN") | .message')" 'string [english] does not match pattern ^[a-z]{2}_[A-Z]{2}$'
create Nope pg '{"a":1}'
error_shape "unknown schema" 400 CFG_SCHEMA_NOT_FOUND "No MDMS v2 schema found for configCode=Nope"
create Broken pg '{"a":1}'
error_shape "MDMS 500" 400 MDMS_VALIDATION_FAILED
ok "MDMS 500: message names the cause" grep -q '^Could not fetch config schema from MDMS v2: .*500' <<< "$(j '.Errors[0].message')"
# The Spring Boot 3 text. Spring 7's exception message adds 'on POST request for "<MDMS URL>"',
# which the service must not hand to API clients.
eq "MDMS 500: message is exactly the Boot 3 text, no MDMS URL" "$(j '.Errors[0].message')" \
  'Could not fetch config schema from MDMS v2: 500 Server Error: "{"Errors":[{"code":"BOOM"}]}"'
eq "rejected creates store nothing" "$(sql "SELECT count(*) FROM eg_config_data")" "$ROWS"

# --- more rows for search and resolve
SEEDED=0
seed() {
  create "$@"
  [ "$ST" = 201 ] && SEEDED=$((SEEDED + 1))
  LAST_ID=$(j .configData[0].id)
  sleep 0.02
}
seed TemplateBinding '*' '{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"WHATSAPP","templateId":"tpl-star","locale":"en_IN"}'
seed TemplateBinding pg '{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"WHATSAPP","templateId":"tpl-state","locale":"en_IN"}'
seed TemplateBinding pg '{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"SMS","templateId":"tpl-state-sms","locale":"en_IN"}'
seed TemplateBinding pg.citya '{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"SMS","templateId":"tpl-city-sms","locale":"pt_BR","paramOrder":["complaintNo"]}'
ID_CITY_SMS=$LAST_ID
seed NotificationChannel pg.citya '{"code":"WHATSAPP","name":"WhatsApp","enabled":true,"priority":1}'
seed NotificationChannel pg.citya '{"code":"SMS","name":"SMS","enabled":false,"priority":2}'
eq "seed rows created" "$SEEDED" 6
eq "NotificationChannel unique identifier" "$(sql "SELECT string_agg(uniqueidentifier, ',' ORDER BY uniqueidentifier) FROM eg_config_data WHERE schemacode='NotificationChannel'")" "SMS,WHATSAPP"

# --- search (exact tenant, filters, JSONB containment, paging)
search '{"tenantId":"pg.citya","schemaCode":"TemplateBinding"}'
eq "search: 200" "$ST" 200
eq "search: response keys" "$(jc 'keys')" '["ResponseInfo","configData","pagination"]'
eq "search: newest first" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-city-sms,tpl-city"
eq "search: pagination" "$(jc '.pagination')" '{"limit":100,"offSet":0,"totalCount":2}'
eq "search: data read back from jsonb" "$(jc '.configData[] | select(.id=="'"$ID_CITY"'") | .data')" "$(norm "$TB_CITY")"
eq "search: audit read back" "$(j '.configData[] | select(.id=="'"$ID_CITY"'") | .auditDetails | [.createdBy, (.createdTime|type)] | join("|")')" "bb-user|number"
search '{"tenantId":"pg.citya","criteria":{"channel":"SMS"}}'
eq "search: jsonb scalar filter" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-city-sms"
eq "search: totalCount honours filter" "$(j .pagination.totalCount)" 1
search '{"tenantId":"pg.citya","criteria":{"meta":{"region":"north"}}}'
eq "search: jsonb nested-object filter" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-city"
search '{"tenantId":"pg.citya","criteria":{"paramOrder":["status"]}}'
eq "search: jsonb array containment" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-city"
search '{"tenantId":"pg.citya","schemaCode":"NotificationChannel","criteria":{"enabled":true}}'
eq "search: jsonb boolean filter" "$(j '[.configData[].data.code] | join(",")')" "WHATSAPP"
search '{"tenantId":"pg.citya","schemaCode":"NotificationChannel","criteria":{"priority":2}}'
eq "search: jsonb number filter" "$(j '[.configData[].data.code] | join(",")')" "SMS"
search '{"tenantId":"pg.citya","ids":["'"$ID_CITY"'","'"$ID_CITY_SMS"'"]}'
eq "search: ids filter" "$(j '.configData | length')" 2
search '{"tenantId":"pg.citya","uniqueIdentifiers":["SMS"]}'
eq "search: uniqueIdentifiers filter" "$(j '[.configData[] | .schemaCode + ":" + .data.code] | join(",")')" "NotificationChannel:SMS"
search '{"tenantId":"pg.citya","schemaCode":"TemplateBinding","limit":1,"offset":1}'
eq "search: limit/offset" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-city"
eq "search: paging echoed, total unaffected" "$(jc '.pagination')" '{"limit":1,"offSet":1,"totalCount":2}'
search '{"tenantId":"pg"}'
eq "search: exact tenant only (no parent/child)" "$(j '[.configData[].data.templateId] | sort | join(",")')" "tpl-state,tpl-state-sms"
search '{"tenantId":"*"}'
eq "search: wildcard tenant row" "$(j '[.configData[].data.templateId] | join(",")')" "tpl-star"
search '{"tenantId":"pg.citya","isActive":true}'
eq "search: isActive filter" "$(j '.pagination.totalCount')" 4

# --- resolve (tenant fallback chain)
resolve TemplateBinding pg.citya '{"channel":"WHATSAPP"}'
eq "resolve: 200" "$ST" 200
eq "resolve: response keys" "$(jc 'keys')" '["ResponseInfo","configData","resolutionMeta"]'
eq "resolve: configData is one object" "$(j '.configData | type')" object
eq "resolve: city wins" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "pg.citya|tpl-city"
resolve TemplateBinding pg.cityb '{"channel":"WHATSAPP"}'
eq "resolve: falls back to state" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "pg|tpl-state"
resolve TemplateBinding mz.maputo '{"channel":"WHATSAPP"}'
eq "resolve: falls back to *" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "*|tpl-star"
resolve TemplateBinding pg.cityb '{"channel":"SMS"}'
eq "resolve: criteria picks the row" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "pg|tpl-state-sms"
resolve TemplateBinding pg.citya.ward1 '{"meta":{"region":"north"}}'
eq "resolve: three-level tenant, nested criteria" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "pg.citya|tpl-city"
resolve TemplateBinding pg.citya '{"channel":"SMS","locale":"pt_BR"}'
eq "resolve: multi-key criteria" "$(j '.configData.data.templateId')" "tpl-city-sms"
resolve NotThere pg
error_shape "resolve: nothing found" 400 CONFIG_NOT_RESOLVED
ok "resolve: nothing found message" grep -q '^No config found for schemaCode=NotThere tenantId=pg' <<< "$(j '.Errors[0].message')"

# --- update
TB_CITY_V2='{"eventName":"COMPLAINTS.WORKFLOW.APPLY","channel":"WHATSAPP","templateId":"tpl-city-v2","locale":"en_IN","meta":{"region":"north"}}'
post /config/v1/_update/Whatever "{\"RequestInfo\":$RI_EDITOR,\"configData\":{\"id\":\"$ID_CITY\",\"tenantId\":\"hijack\",\"uniqueIdentifier\":\"hijack\",\"isActive\":false,\"data\":$TB_CITY_V2}}"
eq "update: 200" "$ST" 200
eq "update: identity kept from stored row" "$(j '.configData[0] | [.id,.tenantId,.schemaCode,.uniqueIdentifier,(.isActive|tostring)] | join("|")')" \
  "$ID_CITY|pg.citya|TemplateBinding|COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN|false"
eq "update: audit (creator kept, editor set)" "$(j '.configData[0].auditDetails | [.createdBy,.lastModifiedBy] | join("|")')" "bb-user|bb-editor"
eq "update: ResponseInfo echoes msgId" "$(j .ResponseInfo.resMsgId)" bb-2
eq "update: row" \
  "$(sql "SELECT tenantid||'|'||schemacode||'|'||isactive||'|'||createdby||'|'||lastmodifiedby||'|'||(lastmodifiedtime > createdtime)||'|'||(data->>'templateId') FROM eg_config_data WHERE id='$ID_CITY'")" \
  "pg.citya|TemplateBinding|false|bb-user|bb-editor|true|tpl-city-v2"
eq "update: stored jsonb replaced" "$(sql "SELECT data = '$TB_CITY_V2'::jsonb FROM eg_config_data WHERE id='$ID_CITY'")" t
resolve TemplateBinding pg.citya '{"channel":"WHATSAPP"}'
eq "resolve: inactive row is skipped" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.templateId')" "pg|tpl-state"
search '{"tenantId":"pg.citya","isActive":false}'
eq "search: inactive row" "$(j '[.configData[].id] | join(",")')" "$ID_CITY"
create TemplateBinding pg.citya "$TB_CITY"
error_shape "re-create over an inactive row hits the primary key" 500 INTERNAL_SERVER_ERROR
eq "re-create: still one row" "$(sql "SELECT count(*) FROM eg_config_data WHERE tenantid='pg.citya' AND uniqueidentifier='COMPLAINTS.WORKFLOW.APPLY.WHATSAPP.en_IN'")" 1
post /config/v1/_update/TemplateBinding '{"RequestInfo":{},"configData":{"id":"nope","data":{}}}'
error_shape "update: unknown id" 400 CONFIG_NOT_FOUND "No config entry found with id=nope"
post /config/v1/_update/TemplateBinding '{"RequestInfo":{},"configData":{"data":{}}}'
error_shape "update: missing id" 400 INVALID_ID "id is required for update"

# --- request validation
post /config/v1/_create/TemplateBinding '{"configData":{"tenantId":"pg","data":{}}}'
error_shape "validation: no RequestInfo" 400 INVALID_FIELD "requestInfo: must not be null"
post /config/v1/_search '{"RequestInfo":{}}'
error_shape "validation: no criteria" 400 INVALID_FIELD "criteria: must not be null"
post /config/v1/_resolve '{"RequestInfo":{},"resolveRequest":{}}'
eq "validation: nested resolve params" "$(jc '[.Errors[].message] | sort')" \
  '["resolveRequest.schemaCode: must not be null","resolveRequest.tenantId: must not be null"]'
post /config/v1/_create/TemplateBinding '{"RequestInfo":{},"configData":{"data":{"a":1}}}'
error_shape "validation: no tenantId" 400 INVALID_TENANT_ID "tenantId is required"

# --- JSON fidelity and unknown fields
FREE='{"key":"rt-1","text":"नमस्ते — Olá, São Tomé ✓","quote":"a\"b\\c","big":9007199254740993,"dec":0.1,"neg":-17,"flag":false,"nothing":null,"emptyObj":{},"emptyArr":[],"when":"2026-12-01T10:15:30+05:30","nested":{"list":[{"k":1},{"k":2,"inner":[true,null,"x"]}]}}'
create FreeForm pg "$FREE"
eq "json: create 201" "$ST" 201
ok "json: big integer exact in create response" grep -q '"big":9007199254740993' "$RB"
ID_FREE=$(j .configData[0].id)
eq "json: big integer exact in jsonb" "$(sql "SELECT data->>'big' FROM eg_config_data WHERE id='$ID_FREE'")" 9007199254740993
eq "json: unicode stored" "$(sql "SELECT data->>'text' FROM eg_config_data WHERE id='$ID_FREE'")" "नमस्ते — Olá, São Tomé ✓"
eq "json: escaped quote/backslash stored" "$(sql "SELECT data->>'quote' FROM eg_config_data WHERE id='$ID_FREE'")" 'a"b\c'
eq "json: null and empty containers stored" "$(sql "SELECT (data->'nothing')::text||'|'||(data->'emptyObj')::text||'|'||(data->'emptyArr')::text FROM eg_config_data WHERE id='$ID_FREE'")" "null|{}|[]"
search '{"tenantId":"pg","ids":["'"$ID_FREE"'"]}'
ok "json: big integer exact in search response" grep -q '"big":9007199254740993' "$RB"
ok "json: unicode in search response" grep -q 'नमस्ते — Olá, São Tomé ✓' "$RB"
eq "json: search data equals request" "$(jc '.configData[0].data | del(.big)')" "$(jq -cS 'del(.big)' <<< "$FREE")"
eq "json: date-like string stays a string" "$(j '.configData[0].data.when | type')" string
post /config/v1/_create/FreeForm "{\"extraTop\":1,\"RequestInfo\":{\"requesterId\":\"system\",\"correlationId\":\"c1\",\"userInfo\":{\"uuid\":\"u\",\"unknownUserField\":[1]}},\"configData\":{\"tenantId\":\"pg\",\"foo\":\"bar\",\"data\":{\"key\":\"rt-2\"}}}"
eq "json: unknown request fields are ignored" "$ST" 201
eq "json: unknown fields are not echoed" "$(j '.configData[0] | has("foo")')" false

# --- framework errors go through the catch-all handler
post /config/v1/_search '{"RequestInfo": {,,}'
error_shape "malformed JSON" 500 INTERNAL_SERVER_ERROR
call GET /config/v1/_search
error_shape "wrong HTTP method" 500 INTERNAL_SERVER_ERROR
post /config/v1/_search 'hello' text/plain
error_shape "unsupported content type" 500 INTERNAL_SERVER_ERROR

call GET /health
eq "health still UP after phase A" "$(j .status)" UP
stop_service A

# ================================================================== phase B
# Helm-like settings: encryption on. Same database, so this is also a restart over an
# already-migrated schema.
PHASE=B
if ! start_service B true; then
  docker logs "$SVC" > "$OUT/service-B.log" 2>&1
  echo "service did not restart; see $OUT/service-B.log" >&2
fi
eq "restart: flyway history unchanged" "$(sql "SELECT count(*) FROM flyway_schema_history")" "$FLYWAY_ROWS"

PD1='{"providerName":"twilio","channel":"WHATSAPP","priority":1,"credentials":{"accountSid":"AC123","authToken":"tok-1"},"novuApiKey":"nk-1"}'
ENC_BEFORE=$(stub_count "$ENC")
create ProviderDetail pg "$PD1"
eq "encrypt: create 201" "$ST" 201
eq "encrypt: unique identifier from integer field" "$(j .configData[0].uniqueIdentifier)" "twilio.WHATSAPP.1"
eq "encrypt: response carries ciphertext" "$(j '.configData[0].data | [.credentials,.novuApiKey] | join("|")')" "ENC|cred-1|ENC|nk-1"
ID_PD=$(j .configData[0].id)
eq "encrypt: one call to enc-service" "$(( $(stub_count "$ENC") - ENC_BEFORE ))" 1
eq "encrypt: request body" "$(stub_last_body "$ENC")" \
  "$(norm '{"encryptionRequests":[{"tenantId":"pg","type":"Normal","value":"{accountSid=AC123, authToken=tok-1}"},{"tenantId":"pg","type":"Normal","value":"nk-1"}]}')"
eq "encrypt: request Content-Type" "$(stub_last_header "$ENC" content-type | cut -d';' -f1)" application/json
eq "encrypt: stored ciphertext" "$(sql "SELECT (data->>'credentials')||'|'||(data->>'novuApiKey')||'|'||(data->>'providerName') FROM eg_config_data WHERE id='$ID_PD'")" "ENC|cred-1|ENC|nk-1|twilio"
eq "encrypt: no plaintext secret in the row" "$(sql "SELECT data::text LIKE '%tok-1%' OR data::text LIKE '%\"nk-1\"%' FROM eg_config_data WHERE id='$ID_PD'")" f

DEC_BEFORE=$(stub_count "$DEC")
search '{"tenantId":"pg","schemaCode":"ProviderDetail"}'
eq "decrypt: search 200" "$ST" 200
eq "decrypt: credentials back as an object" "$(jc '.configData[0].data.credentials')" '{"accountSid":"AC123","authToken":"tok-1"}'
eq "decrypt: api key back in plaintext" "$(j .configData[0].data.novuApiKey)" nk-1
eq "decrypt: one call to enc-service" "$(( $(stub_count "$DEC") - DEC_BEFORE ))" 1
eq "decrypt: request body is a JSON array" "$(stub_last_body "$DEC")" '["ENC|cred-1","ENC|nk-1"]'
resolve ProviderDetail pg.citya '{"providerName":"twilio"}'
eq "decrypt: resolve" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.novuApiKey + "|" + .configData.data.credentials.authToken')" "pg|nk-1|tok-1"

post /config/v1/_update/ProviderDetail "{\"RequestInfo\":$RI_EDITOR,\"configData\":{\"id\":\"$ID_PD\",\"data\":{\"providerName\":\"twilio\",\"channel\":\"WHATSAPP\",\"priority\":1,\"credentials\":{\"accountSid\":\"AC123\",\"authToken\":\"tok-2\"},\"novuApiKey\":\"nk-2\"}}}"
eq "encrypt: update 200" "$ST" 200
eq "encrypt: update stores new ciphertext" "$(sql "SELECT (data->>'credentials')||'|'||(data->>'novuApiKey') FROM eg_config_data WHERE id='$ID_PD'")" "ENC|cred-2|ENC|nk-2"
search '{"tenantId":"pg","ids":["'"$ID_PD"'"]}'
eq "decrypt: after update" "$(j '.configData[0].data | .novuApiKey + "|" + .credentials.authToken')" "nk-2|tok-2"

ROWS=$(sql "SELECT count(*) FROM eg_config_data")
create TemplateBinding pg.cityc '{"eventName":"BOOM","channel":"EMAIL","templateId":"t","locale":"en_IN","novuApiKey":"boom"}'
error_shape "encrypt: enc-service 500" 400 ENCRYPTION_HTTP_ERROR
ok "encrypt: enc-service 500 message" grep -q '^HTTP error from encryption service: 500' <<< "$(j '.Errors[0].message')"
eq "encrypt: failed create stores nothing" "$(sql "SELECT count(*) FROM eg_config_data")" "$ROWS"

create TemplateBinding pg.cityc '{"eventName":"E2","channel":"EMAIL","templateId":"t","locale":"en_IN","novuApiKey":"tb-key"}'
eq "encrypt: TemplateBinding key" "$ST|$(sql "SELECT data->>'novuApiKey' FROM eg_config_data WHERE tenantid='pg.cityc'")" "201|ENC|tb-key"
resolve TemplateBinding pg.cityc.x '{"channel":"EMAIL"}'
eq "decrypt: resolve TemplateBinding key" "$(j '.resolutionMeta.matchedTenant + "|" + .configData.data.novuApiKey')" "pg.cityc|tb-key"

search '{"tenantId":"pg.citya","schemaCode":"TemplateBinding"}'
eq "phase A rows readable after restart" "$ST|$(j '.pagination.totalCount')" "200|2"
eq "every outbound call matched a stub mapping" "$(curl -s "$ADMIN/requests/unmatched" | jq '.requests | length')" 0

call GET /health
eq "health still UP after phase B" "$(j .status)" UP
stop_service B

# ------------------------------------------------------------------ summary
PHASE=-
TOTAL=$((PASS + FAIL))
{
  echo "image: $IMAGE"
  echo "jar: $JAR"
  echo "checks: $TOTAL  passed: $PASS  failed: $FAIL"
  cat "$OUT/metrics.tsv"
} > "$SUMMARY"
cat "$SUMMARY"
[ "$TOTAL" -gt 0 ] || { echo "no checks ran" >&2; exit 1; }
[ "$FAIL" -eq 0 ]
