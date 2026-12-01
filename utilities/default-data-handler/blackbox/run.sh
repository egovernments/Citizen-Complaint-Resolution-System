#!/bin/bash
# Black-box suite for default-data-handler. See README.md.
#
#   run.sh <jdk-image> <path-to-jar> [out-dir]     the jar on a JDK image (java -jar)
#   run.sh --image <service-image> [out-dir]       the built service image, with its own start.sh
#   e.g. run.sh eclipse-temurin:25-jre target/default-data-handler-1.0.0.jar /tmp/ddh-bb
#
# Starts redpanda, a WireMock stub for every egov service the handler calls, and the handler
# itself, then drives it only over HTTP and Kafka and checks the responses and the exact
# requests the stub received. Uses bash, curl, jq and docker only: nothing here depends on the
# Java or Spring version under test.
set -uo pipefail

if [ $# -lt 2 ]; then
  echo "usage: $0 <jdk-image> <jar> [out-dir] | $0 --image <service-image> [out-dir]" >&2
  exit 2
fi
if [ "$1" = "--image" ]; then
  IMAGE=$2; JAR=""
else
  IMAGE=$1; JAR=$(realpath "$2")
  [ -f "$JAR" ] || { echo "jar not found: $JAR" >&2; exit 2; }
fi
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(mkdir -p "${3:-$HERE/out}" && cd "${3:-$HERE/out}" && pwd)
RES="$HERE/../src/main/resources"

P=${BB_PREFIX:-ddh-bb}
NET=$P-net
APP=$P-app
STUB=$P-stub
RP=$P-redpanda
APP_PORT=${BB_APP_PORT:-41401}
STUB_PORT=${BB_STUB_PORT:-41402}
APP_URL="http://127.0.0.1:$APP_PORT/default-data-handler"
STUB_URL="http://127.0.0.1:$STUB_PORT"
STUB_INTERNAL="http://$STUB:8080"

STATE_TENANT=bbstate   # default.tenant.id: what the startup scheduler seeds
NEW_TENANT=bbnew       # created through POST /tenant/new
KAFKA_TENANT=bbkafka   # created through a create-tenant Kafka event
CORRELATION=bb-corr-1

SUITE_START_S=$(date +%s)
PASS=0
FAIL=0
: > "$OUT/checks.txt"

log()   { echo "[bb] $*" >&2; }
check() { # check <name> <expected> <actual>
  if [ "$2" == "$3" ]; then PASS=$((PASS + 1)); echo "PASS $1" | tee -a "$OUT/checks.txt" >&2
  else FAIL=$((FAIL + 1)); echo "FAIL $1: expected [$2] got [$3]" | tee -a "$OUT/checks.txt" >&2; fi
}
cleanup() {
  docker logs "$APP" > "$OUT/app.log" 2>&1 || true
  if [ -n "${BB_KEEP:-}" ]; then echo "[bb] BB_KEEP set: leaving $P-* containers running" >&2; return; fi
  docker rm -f "$APP" "$APP-prod" "$STUB" "$RP" > /dev/null 2>&1 || true
  docker network rm "$NET" > /dev/null 2>&1 || true
}
trap cleanup EXIT

# run_app <container> <heap opts> <--spring.args...>: jar mode runs `java <heap> -jar` on the
# mounted jar; image mode runs the image's own start.sh with JAVA_OPTS=<heap> and the arguments
# passed as SPRING_APPLICATION_JSON, which Spring Boot reads like command-line properties.
run_app() {
  local name=$1 heap=$2; shift 2
  if [ -n "$JAR" ]; then
    docker run -d --name "$name" --network "$NET" --memory 1g "${PUBLISH[@]}" -v "$JAR:/app/app.jar:ro" "$IMAGE" \
      java $heap -jar /app/app.jar "$@" > /dev/null
  else
    docker run -d --name "$name" --network "$NET" --memory 1g "${PUBLISH[@]}" -e JAVA_OPTS="$heap" \
      -e SPRING_APPLICATION_JSON="$(printf '%s\n' "$@" | jq -R -n '[inputs | ltrimstr("--")
        | capture("^(?<k>[^=]+)=(?<v>.*)$") | {(.k): .v}] | add')" "$IMAGE" > /dev/null
  fi
}

# ---------------------------------------------------------------- expectations from the seed files
N_SCHEMA=$(jq -s 'map(length) | add' "$RES"/schema/*.json)
mapfile -t MDMS_FILES < <(find "$RES/mdmsData" -name '*.json' | sort)
mapfile -t DEV_FILES < <(find "$RES/mdmsData-dev" -name '*.json' | sort)
mapfile -t CONFIG_FILES < <(find "$RES/configData" -name '*.json' | sort)
N_MDMS_RECORDS=$(jq -s 'map(length) | add' "${MDMS_FILES[@]}")
N_DEV_RECORDS=$(jq -s 'map(length) | add' "${DEV_FILES[@]}")
N_CONFIG=$(jq -s 'map(length) | add' "${CONFIG_FILES[@]}")
N_LOC=$(jq -s 'map(length) | add' "$RES"/localisations/*/*.json)
BATCHES=$(( (N_LOC + 99) / 100 ))
N_USERS=$(jq length "$RES/User.json")
N_EMPLOYEES=$(jq length "$RES/HRMS.json")
log "expectations: schemas=$N_SCHEMA mdmsFiles=${#MDMS_FILES[@]}/$N_MDMS_RECORDS devFiles=${#DEV_FILES[@]}/$N_DEV_RECORDS config=$N_CONFIG loc=$N_LOC ($BATCHES batches) users=$N_USERS employees=$N_EMPLOYEES"
[ "${#MDMS_FILES[@]}" -gt 0 ] && [ "$N_SCHEMA" -gt 0 ] && [ "$N_LOC" -gt 0 ] || { echo "seed files not found under $RES" >&2; exit 2; }

# ---------------------------------------------------------------- infrastructure
BB_KEEP= cleanup   # remove leftovers from an earlier run, always
docker network create "$NET" > /dev/null
docker run -d --name "$RP" --network "$NET" --memory 1g egovio/redpanda:v24.1.1 \
  redpanda start --smp 1 --memory 512M --overprovisioned --node-id 0 --check=false \
  --kafka-addr PLAINTEXT://0.0.0.0:9092 --advertise-kafka-addr PLAINTEXT://$RP:9092 > /dev/null
# Docker can take a moment to release a host port after the previous run: retry the bind.
for i in 1 2 3 4 5; do
  docker rm -f "$STUB" > /dev/null 2>&1
  docker run -d --name "$STUB" --network "$NET" --memory 256m -e JAVA_OPTS="-Xmx160m" \
    -p 127.0.0.1:$STUB_PORT:8080 -v "$HERE/mappings:/home/wiremock/mappings:ro" \
    wiremock/wiremock:3.13.1 --port 8080 --disable-banner > /dev/null && break
  sleep 3
done

for i in $(seq 1 60); do docker exec "$RP" rpk cluster health 2>/dev/null | grep -q 'Healthy:.*true' && break; sleep 1; done
docker exec "$RP" rpk topic create create-tenant -p 1 -r 1 > /dev/null 2>&1
for i in $(seq 1 60); do curl -sf "$STUB_URL/__admin/mappings" > /dev/null && break; sleep 1; done
curl -sf "$STUB_URL/__admin/mappings" > /dev/null || { echo "[bb] stub did not come up; aborting" >&2; exit 2; }

# ---------------------------------------------------------------- the service
for i in 1 2 3 4 5; do  # wait for the app's host port to be free (see the stub above)
  ss -ltn 2>/dev/null | grep -q "127.0.0.1:$APP_PORT " || break; sleep 3
done
START_EPOCH=$(date +%s.%N); START_S=$(date +%s)
PUBLISH=(-p 127.0.0.1:$APP_PORT:8080)
run_app "$APP" "-Xms256m -Xmx256m" \
    --spring.kafka.bootstrap-servers=$RP:9092 \
    --default.tenant.id=$STATE_TENANT \
    --egov.mdms.host=$STUB_INTERNAL --egov.localization.host=$STUB_INTERNAL \
    --egov.user.host=$STUB_INTERNAL --egov.user.otp.host=$STUB_INTERNAL \
    --egov.tenant.management.host=$STUB_INTERNAL --egov.config.host=$STUB_INTERNAL/ \
    --egov.workflow.host=$STUB_INTERNAL --egov.hrms.host=$STUB_INTERNAL \
    --egov.boundary.host=$STUB_INTERNAL --egov.infra.indexer.host=$STUB_INTERNAL/ \
    --logging.level.org.springframework=INFO --logging.level.org.springframework.web=INFO

UP=""
for i in $(seq 1 180); do
  if [ "$(curl -s -o /dev/null -w '%{http_code}' "$APP_URL/health")" == "200" ]; then UP=yes; break; fi
  if [ "$(docker inspect -f '{{.State.Running}}' "$APP" 2>/dev/null)" != "true" ]; then break; fi
  sleep 0.5
done
READY_EPOCH=$(date +%s.%N)
check "A1 service starts and /health answers 200" yes "$UP"
if [ -z "$UP" ]; then docker logs "$APP" 2>&1 | tail -60 >&2; exit 1; fi
STARTED_LINE=""
for i in $(seq 1 40); do  # /health can answer just before the "Started" line is logged
  STARTED_LINE=$(docker logs "$APP" 2>&1 | grep -m1 -o 'Started DefaultDataHandlerApplication in [0-9.]* seconds')
  [ -n "$STARTED_LINE" ] && break; sleep 0.25
done
SPRING_SECONDS=$(echo "$STARTED_LINE" | grep -o '[0-9.]*' | head -1)
WALL_SECONDS=$(awk "BEGIN {printf \"%.1f\", $READY_EPOCH - $START_EPOCH}")
check "A2 health status is UP" UP "$(curl -s "$APP_URL/health" | jq -r .status)"
if [ -z "$JAR" ]; then
  # The service image's healthcheck tool, as the compose stack and the Ansible deploy use it.
  check "A3 image: wget inside the container reaches /health" 0 \
    "$(docker exec "$APP" wget -qO- http://127.0.0.1:8080/default-data-handler/health > /dev/null 2>&1; echo $?)"
fi

# ---------------------------------------------------------------- journal helpers
stub_count() { # stub_count <urlPath-or-pattern-json-fragment> <jsonpath> <value>
  curl -s -X POST "$STUB_URL/__admin/requests/count" -H 'Content-Type: application/json' \
    -d "{\"method\":\"POST\",$1,\"bodyPatterns\":[{\"matchesJsonPath\":{\"expression\":\"$2\",\"equalTo\":\"$3\"}}]}" | jq -r .count
}
await_count() { # await_count <want> <timeout-s> <args for stub_count...>; prints the settled count
  local want=$1 timeout=$2; shift 2
  local deadline=$(( $(date +%s) + timeout )) n=0 last=-1
  while [ "$(date +%s)" -lt $deadline ]; do n=$(stub_count "$@"); [ "$n" -ge "$want" ] && break; sleep 1; done
  while [ "$n" != "$last" ] && [ "$(date +%s)" -lt $deadline ]; do last=$n; sleep 3; n=$(stub_count "$@"); done
  echo "$n"
}
snapshot() { # compact journal: [{t, method, path, query, headers(lower-case), body(parsed)}], oldest first
  # One GET of the whole journal does not fit the stub's 256 MB cap, so fetch it in disjoint slices.
  local pat
  : > "$OUT/journal.jsonl"
  for pat in '/mdms-v2/v2/_create/.*' '/mdms-v2/v2/_search' '/mdms-v2/schema/v1/_create' '/localization/.*' \
             '/(?!mdms-v2/v2/_create/|mdms-v2/v2/_search|mdms-v2/schema/v1/_create|localization/).*'; do
    curl -s -X POST "$STUB_URL/__admin/requests/find" -H 'Content-Type: application/json' \
      -d "$(jq -nc --arg p "$pat" '{urlPathPattern: $p}')" > "$OUT/journal-part.json"
    jq -c '.requests[] | {t: .loggedDate, method, path: (.url | split("?")[0]), query: (.url | split("?")[1] // null),
        headers: (.headers | with_entries(.key |= ascii_downcase)), body: (.body | fromjson? // .)}' \
      "$OUT/journal-part.json" >> "$OUT/journal.jsonl" \
      || echo "[bb] journal slice $pat is not JSON: $(head -c 300 "$OUT/journal-part.json")" >&2
  done
  rm -f "$OUT/journal-part.json"
  jq -s 'sort_by(.t)' "$OUT/journal.jsonl" > "$OUT/journal.json"
  STUB_TOTAL=$(curl -s -X POST "$STUB_URL/__admin/requests/count" -H 'Content-Type: application/json' -d '{"method":"ANY","urlPathPattern":".*"}' | jq -r .count)
}
recent() { # the newest N requests, in arrival order (WireMock lists newest first)
  curl -s "$STUB_URL/__admin/requests?limit=$1" | jq '[.requests[].request | {method, path: (.url | split("?")[0]),
     query: (.url | split("?")[1] // null), body: (.body | fromjson? // .)}] | reverse'
}
q() { jq -r "$1" "$OUT/journal.json"; }
canon_sort() { # stdin: JSON array -> canonical (key-sorted) array sorted by the given jq expression
  jq -c '.[]' | jq -cS . | jq -cs "sort_by($1)"
}

RI_STATE=$(jq -c '.RequestInfo' "$RES/requestInfo.json" | sed "s/{tenantid}/$STATE_TENANT/g")

# ---------------------------------------------------------------- B. scheduled startup seeding (10 s after start)
log "waiting for the scheduled startup run to upsert $((2 * BATCHES)) localisation batches for $STATE_TENANT"
SCHED_LOC=$(await_count $((2 * BATCHES)) 240 '"urlPath":"/localization/messages/v1/_upsert"' '$.tenantId' $STATE_TENANT)
check "B1 scheduled run: localisation batches (default + dev path)" $((2 * BATCHES)) "$SCHED_LOC"

# ---------------------------------------------------------------- C. POST /tenant/new
NEW_REQ=$(jq -nc --arg t $NEW_TENANT '{RequestInfo:{apiId:"Rainmaker",ver:"1.0",ts:1700000000000,authToken:"tok-1",msgId:"m-1|en_IN",
  userInfo:{id:7,uuid:"uuid-7",userName:"admin",tenantId:"other",type:"EMPLOYEE",roles:[{code:"SUPERUSER",name:"Super",tenantId:"other"}]},
  unknownInRequestInfo:"ignored"}, targetTenantId:$t, unknownTopLevel:{x:1}}')
curl -s -o "$OUT/tenant-new.body" -D "$OUT/tenant-new.headers" -w '%{http_code}' -X POST "$APP_URL/tenant/new" \
  -H 'Content-Type: application/json' -H "x-correlation-id: $CORRELATION" -d "$NEW_REQ" > "$OUT/tenant-new.status"
check "C1 /tenant/new answers 202" 202 "$(cat "$OUT/tenant-new.status")"
check "C2 /tenant/new response body" \
  "$(jq -cS -n --arg t $NEW_TENANT '{ResponseInfo:{apiId:"Rainmaker",ver:"1.0",ts:1700000000000,resMsgId:"uief87324",msgId:"m-1|en_IN",status:"successful"},targetTenantId:$t,module:null,schemaCodes:null,onlySchemas:null}')" \
  "$(jq -cS . "$OUT/tenant-new.body")"
check "C3 /tenant/new response content type" "application/json" "$(grep -i '^content-type:' "$OUT/tenant-new.headers" | head -1 | cut -d' ' -f2 | tr -d '\r;' )"
NEW_LOC=$(await_count $BATCHES 120 '"urlPath":"/localization/messages/v1/_upsert"' '$.tenantId' $NEW_TENANT)

# ---------------------------------------------------------------- D. error contract
err() { jq -cS -n --arg id "$1" --arg code "$2" --arg msg "$3" \
  '{ResponseInfo:null,Errors:[{id:(if $id=="" then null else $id end),parentId:null,code:$code,message:(if $msg=="" then null else $msg end),description:null,params:null}]}'; }
call() { # call <path> <content-type> <body> -> "<status> <compact body>"
  local status
  status=$(curl -s -o "$OUT/err.body" -w '%{http_code}' -X POST "$APP_URL$1" -H "Content-Type: $2" --data-binary "$3")
  echo "$status $(jq -cS . "$OUT/err.body" 2>/dev/null || cat "$OUT/err.body")"
}
check "D1 missing targetTenantId" "400 $(err '' NotNull.newTenantRequest.targetTenantId 'must not be null')" \
  "$(call /tenant/new application/json '{"RequestInfo":{"apiId":"a"}}')"
check "D2 missing RequestInfo" "400 $(err '' NotNull.newTenantRequest.requestInfo 'must not be null')" \
  "$(call /tenant/new application/json '{"targetTenantId":"x"}')"
check "D3 setup without module" "400 $(err '' NotNull.dataSetupRequest.module 'must not be null')" \
  "$(call /defaultdata/setup application/json '{"RequestInfo":{"apiId":"a"},"targetTenantId":"bbsetup"}')"
check "D4 setup with empty schemaCodes" "400 $(err '' Size.dataSetupRequest.schemaCodes 'size must be between 1 and 128')" \
  "$(call /defaultdata/setup application/json '{"RequestInfo":{"apiId":"a"},"targetTenantId":"bbsetup","module":"PGR","schemaCodes":[]}')"
check "D5 valid setup fails: MDMS.json is not shipped (pre-existing)" \
  "400 $(err '' IO_EXCEPTION 'Error reading or mapping JSON file: class path resource [MDMS.json] cannot be opened because it does not exist')" \
  "$(call /defaultdata/setup application/json '{"RequestInfo":{"apiId":"a"},"targetTenantId":"bbsetup","module":"PGR"}')"
check "D6 truncated JSON" "400 $(err '' JsonMappingException 'Failed to deserialize certain JSON fields')" \
  "$(call /tenant/new application/json '{"RequestInfo": {')"
check "D7 wrong JSON type" "400 $(err '' JsonMappingException 'Failed to deserialize certain JSON fields')" \
  "$(call /tenant/new application/json '{"RequestInfo":{"apiId":"a"},"targetTenantId":{"a":1}}')"
R=$(call /tenant/new application/json '{not json}')
check "D8 invalid JSON syntax: status and code" "400 JsonParseException" "$(echo "$R" | cut -d' ' -f1) $(echo "$R" | cut -d' ' -f2- | jq -r '.Errors[0].code')"
check "D9 empty body" "400 $(err '' MissingJsonException 'JSON body has errors or is missing')" "$(call /tenant/new application/json '')"
check "D10 text/plain body" "400 $(err UnsupportedMediaType 'An unsupported media Type was used - text/plain' '')" \
  "$(call /tenant/new text/plain '{"targetTenantId":"x"}')"
GET_STATUS=$(curl -s -o "$OUT/err.body" -w '%{http_code}' "$APP_URL/tenant/new")
check "D11 GET on a POST endpoint" "400 $(err HttpRequestMethodNotSupportedException 'An unhandled exception occurred on the server' "Request method 'GET' is not supported")" \
  "$GET_STATUS $(jq -cS . "$OUT/err.body")"
# Spring Framework 7's wording; Spring 6 said 'No static resource nope.'
check "D12 unknown path" "400 $(err NoResourceFoundException 'An unhandled exception occurred on the server' "No static resource nope for request '/default-data-handler/nope'.")" \
  "$(call /nope application/json '{}')"

# ---------------------------------------------------------------- E. create-tenant Kafka event
log "waiting for the TenantManagement consumer group to own create-tenant"
for i in $(seq 1 60); do
  docker exec "$RP" rpk group describe TenantManagement 2>/dev/null | grep -Eq '^STATE +Stable' && break
  sleep 1
done
docker exec "$RP" rpk group describe TenantManagement > "$OUT/group-before.txt" 2>&1
EVENT=$(jq -nc --arg t $KAFKA_TENANT '{RequestInfo:{apiId:"Rainmaker",msgId:"k-1",ts:1700000000000,userInfo:{id:5,uuid:"replaced-by-listener"}},
  tenant:{id:"t-1",code:$t,name:"Kafka Tenant",email:("admin@"+$t+".org"),parentId:null,isActive:true,additionalAttributes:{region:"North"},unknownField:"ignored"}}')
echo "$EVENT" | docker exec -i "$RP" rpk topic produce create-tenant -k $KAFKA_TENANT -H '__TypeId__:com.example.NotOnTheClasspath' -z none > "$OUT/produce.txt" 2>&1
check "E1 create-tenant event produced" 0 "$?"
KAFKA_OTP=$(await_count 1 90 '"urlPath":"/user-otp/v1/_send"' '$.otp.tenantId' $KAFKA_TENANT)
sleep 5  # let any redelivery show up before the snapshot
recent 40 > "$OUT/kafka-recent.json"   # the scheduler and /tenant/new are done: the newest calls are the listener's

# ---------------------------------------------------------------- snapshot and verify the journal
NEW_LOC=$(await_count $BATCHES 60 '"urlPath":"/localization/messages/v1/_upsert"' '$.tenantId' $NEW_TENANT)
snapshot; SNAPSHOT_S=$(date +%s)
log "journal: $(q length) requests, $(( SNAPSHOT_S - START_S ))s after start"
check "J1 journal snapshot holds every request the stub received" "$STUB_TOTAL" "$(q length)"

# B. scheduled run
check "B2 scheduled run: one schema create per SchemaDefinition" "$N_SCHEMA" \
  "$(q "[.[] | select(.path==\"/mdms-v2/schema/v1/_create\" and .body.SchemaDefinition.tenantId==\"$STATE_TENANT\")] | length")"
check "B3 scheduled run: SchemaDefinitions sent exactly as shipped" \
  "$(jq -cS -s "[.[][]] | sort_by(.code)" "$RES"/schema/*.json | sed "s/{tenantid}/$STATE_TENANT/g")" \
  "$(q "[.[] | select(.path==\"/mdms-v2/schema/v1/_create\" and .body.SchemaDefinition.tenantId==\"$STATE_TENANT\") | .body.SchemaDefinition] | sort_by(.code)" | jq -cS .)"
check "B4 scheduled run: schema create RequestInfo is requestInfo.json (non-null fields)" "[$(echo "$RI_STATE" | jq -cS 'del(.plainAccessRequest)')]" \
  "$(q "[.[] | select(.path==\"/mdms-v2/schema/v1/_create\" and .body.SchemaDefinition.tenantId==\"$STATE_TENANT\") | .body.RequestInfo | del(.. | nulls) | del(.plainAccessRequest)] | unique" | jq -cS .)"
check "B4b scheduled run: empty plainAccessRequest is sent with null fields" '[{"plainRequestFields":null,"recordId":null}]' \
  "$(q "[.[] | select(.path==\"/mdms-v2/schema/v1/_create\" and .body.SchemaDefinition.tenantId==\"$STATE_TENANT\") | .body.RequestInfo.plainAccessRequest] | unique" | jq -cS .)"
check "B5 scheduled run: one limit-1 existence search per data file (default + dev)" "$(( ${#MDMS_FILES[@]} + ${#DEV_FILES[@]} ))" \
  "$(q "[.[] | select(.path==\"/mdms-v2/v2/_search\" and .body.MdmsCriteria.tenantId==\"$STATE_TENANT\" and .body.MdmsCriteria.limit==1)] | length")"
check "B6 scheduled run: MDMS records created (default + dev)" "$(( N_MDMS_RECORDS + N_DEV_RECORDS ))" \
  "$(q "[.[] | select((.path|startswith(\"/mdms-v2/v2/_create/\")) and .body.Mdms.tenantId==\"$STATE_TENANT\")] | length")"
check "B7 scheduled run: every MDMS create path ends in its schemaCode" 0 \
  "$(q "[.[] | select((.path|startswith(\"/mdms-v2/v2/_create/\")) and .body.Mdms.tenantId==\"$STATE_TENANT\") | select(.path != (\"/mdms-v2/v2/_create/\" + .body.Mdms.schemaCode))] | length")"
check "B8 scheduled run: config-service creates" "$N_CONFIG" \
  "$(q "[.[] | select(.path|test(\"^/+config-service/config/v1/_create/\")) | select(.body.configData.tenantId==\"$STATE_TENANT\")] | length")"
check "B9 scheduled run: config-service paths (host ends in '/', RestTemplate collapses '//')" \
  "$(for f in "${CONFIG_FILES[@]}"; do n=$(basename "$f" .json); for i in $(seq 1 "$(jq length "$f")"); do echo "/config-service/config/v1/_create/$n"; done; done | sort | jq -R . | jq -cs .)" \
  "$(q "[.[] | select(.path|test(\"^/+config-service/\")) | select(.body.configData.tenantId==\"$STATE_TENANT\") | .path] | sort" | jq -c .)"
check "B10 scheduled run: localisation messages upserted (twice)" "$(( 2 * N_LOC ))" \
  "$(q "[.[] | select(.path==\"/localization/messages/v1/_upsert\" and .body.tenantId==\"$STATE_TENANT\") | .body.messages | length] | add")"
check "B11 scheduled run: localisation RequestInfo carries userInfo.id 128" 128 \
  "$(q "[.[] | select(.path==\"/localization/messages/v1/_upsert\" and .body.tenantId==\"$STATE_TENANT\") | .body.RequestInfo.userInfo.id] | unique | join(\",\")")"
if [ $(( SNAPSHOT_S - START_S )) -lt 230 ]; then
  check "B12 scheduled run: no boundaries, employees or users for the default tenant before the 4-minute job" 0 \
    "$(q "[.[] | select(.path|test(\"boundary-service\"))] + [.[] | select(.path==\"/egov-hrms/employees/_create\" and .body.RequestInfo.userInfo.tenantId==\"$STATE_TENANT\")] + [.[] | select(.path==\"/user/users/_createnovalidate\" and .body.requestInfo.userInfo.tenantId==\"$STATE_TENANT\")] | length")"
else
  echo "SKIP B12: snapshot taken $(( SNAPSHOT_S - START_S ))s after start, past the 4-minute job" | tee -a "$OUT/checks.txt" >&2
fi

# C. /tenant/new
RI_NEW=$(echo "$NEW_REQ" | jq -cS --arg t $NEW_TENANT '.RequestInfo | del(.unknownInRequestInfo) | .userInfo.tenantId=$t
  | {apiId,ver,ts,action:null,did:null,key:null,msgId,authToken,correlationId:null,plainAccessRequest:null,
     userInfo:{id:.userInfo.id,userName:.userInfo.userName,name:null,type:.userInfo.type,mobileNumber:null,emailId:null,
       roles:[.userInfo.roles[] | {id:null,name,code,tenantId}],tenantId:.userInfo.tenantId,uuid:.userInfo.uuid}}')
SEL_SCHEMA="select(.path==\"/mdms-v2/schema/v1/_create\" and .body.SchemaDefinition.tenantId==\"$NEW_TENANT\")"
SEL_SEARCH="select(.path==\"/mdms-v2/v2/_search\" and .body.MdmsCriteria.tenantId==\"$NEW_TENANT\")"
SEL_CREATE="select((.path|startswith(\"/mdms-v2/v2/_create/\")) and .body.Mdms.tenantId==\"$NEW_TENANT\")"
SEL_USER="select(.path==\"/user/users/_createnovalidate\" and .body.user.tenantId==\"$NEW_TENANT\")"
SEL_HRMS="select(.path==\"/egov-hrms/employees/_create\" and .body.RequestInfo.userInfo.tenantId==\"$NEW_TENANT\")"
SEL_PWD="select(.path==\"/user/users/_updatenovalidate\" and .body.requestInfo.userInfo.tenantId==\"$NEW_TENANT\")"
SEL_LOC="select(.path==\"/localization/messages/v1/_upsert\" and .body.tenantId==\"$NEW_TENANT\")"
check "C4 /tenant/new: schema creates" "$N_SCHEMA" "$(q "[.[] | $SEL_SCHEMA] | length")"
check "C5 /tenant/new: SchemaDefinitions sent exactly as shipped" \
  "$(jq -cS -s "[.[][]] | sort_by(.code)" "$RES"/schema/*.json | sed "s/{tenantid}/$NEW_TENANT/g")" \
  "$(q "[.[] | $SEL_SCHEMA | .body.SchemaDefinition] | sort_by(.code)" | jq -cS .)"
check "C6 /tenant/new: forwarded RequestInfo (nulls kept, tenant switched, unknown field dropped)" "[$RI_NEW]" \
  "$(q "[.[] | ($SEL_SCHEMA, $SEL_SEARCH, $SEL_CREATE, $SEL_HRMS) | .body.RequestInfo] + [.[] | ($SEL_USER, $SEL_PWD) | .body.requestInfo] | unique" | jq -cS .)"
check "C7 /tenant/new: limit-1 existence searches, exact criteria" \
  "$(for f in "${MDMS_FILES[@]}"; do jq -nc --arg t $NEW_TENANT --arg s "$(basename "$f" .json)" '{tenantId:$t,ids:null,uniqueIdentifiers:null,schemaCode:$s,filters:null,isActive:null,offset:0,limit:1}'; done | jq -cS -s 'sort_by(.schemaCode)')" \
  "$(q "[.[] | $SEL_SEARCH | .body.MdmsCriteria] | sort_by(.schemaCode)" | jq -cS .)"
check "C8 /tenant/new: MDMS records created" "$N_MDMS_RECORDS" "$(q "[.[] | $SEL_CREATE] | length")"
check "C9 /tenant/new: MDMS record data sent exactly as shipped" \
  "$(for f in "${MDMS_FILES[@]}"; do jq -c --arg s "$(basename "$f" .json)" '.[] | {s:$s, d:.}' "$f"; done | sed "s/{tenantid}/$NEW_TENANT/g" | jq -cs . | canon_sort '.s, (.d|tostring)')" \
  "$(q "[.[] | $SEL_CREATE | {s:.body.Mdms.schemaCode, d:.body.Mdms.data}]" | canon_sort '.s, (.d|tostring)')"
check "C10 /tenant/new: Mdms wrapper fields" '[["data","isActive","schemaCode","tenantId"]]' \
  "$(q "[.[] | $SEL_CREATE | .body.Mdms | keys] | unique" | jq -c .)"
check "C11 /tenant/new: users created from User.json" "$(jq -cS --arg t $NEW_TENANT 'map(tostring | gsub("\\{tenantid\\}"; $t) | fromjson) | sort_by(.userName)' "$RES/User.json")" \
  "$(q "[.[] | $SEL_USER | .body.user] | sort_by(.userName)" | jq -cS .)"
check "C12 /tenant/new: employees created from HRMS.json" "$(jq -cS --arg t $NEW_TENANT 'map(tostring | gsub("\\{tenantid\\}"; $t) | fromjson) | sort_by(.code)' "$RES/HRMS.json")" \
  "$(q "[.[] | $SEL_HRMS | .body.Employees[0]] | sort_by(.code)" | jq -cS .)"
check "C13 /tenant/new: one password reset per employee, with eGov@123" \
  "$(jq -cn --argjson n "$N_EMPLOYEES" '[range($n) | {userName:"EMP-USER",name:"Stub Employee",tenantId:"stub",roles:[],password:"eGov@123"}]' | jq -cS .)" \
  "$(q "[.[] | $SEL_PWD | .body.user]" | jq -cS .)"
check "C14 /tenant/new: localisation batches" "$BATCHES" "$(q "[.[] | $SEL_LOC] | length")"
check "C15 /tenant/new: localisation messages, each sent once" \
  "$(for f in "$RES"/localisations/*/*.json; do if [ "$(basename "$f")" == dynamic-labels.json ]; then sed "s/{tenantid}/${NEW_TENANT^^}/g" "$f"; else cat "$f"; fi; done | jq -c '.[] | {code, message, module, locale}' | jq -cs . | canon_sort '.code, .locale, .module, .message' | md5sum | cut -c1-32)" \
  "$(q "[.[] | $SEL_LOC | .body.messages[]]" | canon_sort '.code, .locale, .module, .message' | md5sum | cut -c1-32)"
check "C16 /tenant/new: synchronous calls carry the caller's x-correlation-id" "[\"$CORRELATION\"]" \
  "$(q "[.[] | ($SEL_SCHEMA, $SEL_SEARCH, $SEL_CREATE, $SEL_USER, $SEL_HRMS, $SEL_PWD) | .headers[\"x-correlation-id\"]] | unique" | jq -c .)"
check "C17 /tenant/new: async localisation carries no correlation id" true \
  "$(q "[.[] | $SEL_LOC | .headers[\"x-correlation-id\"] // \"\"] | all(. == \"\")")"
check "C18 /tenant/new: nothing else was called for the tenant" \
  "$(q "[.[] | ($SEL_SCHEMA, $SEL_SEARCH, $SEL_CREATE, $SEL_USER, $SEL_HRMS, $SEL_PWD, $SEL_LOC)] | length")" \
  "$(q "[.[] | select(.body|tostring|contains(\"\\\"$NEW_TENANT\\\"\"))] | length")"
check "C19 all outbound calls are JSON POSTs" '["POST application/json"]' \
  "$(q '[.[] | .method + " " + (.headers["content-type"] | split(";")[0])] | unique' | jq -c .)"

check "C20 outbound bodies are sent with Content-Length, never chunked" '[]' \
  "$(q '[.[] | select((.headers["content-length"] // "") == "" or ((.headers["transfer-encoding"] // "") | ascii_downcase | contains("chunked")))] | map(.path) | unique' | jq -c .)"

# E. Kafka
check "E2 Kafka: listener call order for one delivery" \
  '["/mdms-v2/defaultdata/_create","/mdms-v2/v2/_search","/mdms-v2/defaultdata/_create","/egov-workflow-v2/egov-wf/businessservice/_create","/tenant-management/tenant/config/_search","/user/users/_createnovalidate","/user-otp/v1/_send"]' \
  "$(jq -c "[.[] | select((.body|tostring|contains(\"$KAFKA_TENANT\")) or .query==\"code=$STATE_TENANT\" or (.path==\"/mdms-v2/v2/_search\" and .body.MdmsCriteria.limit==100)) | .path] | .[0:7]" "$OUT/kafka-recent.json")"
check "E3 Kafka: listener replaces userInfo with the fixed system uuid" '["40dceade-992d-4a8f-8243-19dda76a4171"]' \
  "$(q "[.[] | select(.body|tostring|contains(\"$KAFKA_TENANT\")) | (.body.RequestInfo // .body.requestInfo) | select(.msgId==\"k-1\") | .userInfo.uuid] | unique" | jq -c .)"
check "E4 Kafka: TenantBoundary schema copy first, then the other default schemas" \
  "$(jq -cSn --arg t $KAFKA_TENANT --arg d $STATE_TENANT '[{targetTenantId:$t,schemaCodes:["egov-location.TenantBoundary"],onlySchemas:true,defaultTenantId:$d}]')" \
  "$(q "[.[] | select(.path==\"/mdms-v2/defaultdata/_create\" and .body.targetTenantId==\"$KAFKA_TENANT\" and .body.onlySchemas==true) | .body | del(.RequestInfo)] | unique" | jq -cS .)"
check "E5 Kafka: workflow posted for the tenant with no authoring-only notification fields" "$KAFKA_TENANT false" \
  "$(q "[.[] | select(.path==\"/egov-workflow-v2/egov-wf/businessservice/_create\" and .body.BusinessServices[0].tenantId==\"$KAFKA_TENANT\")][0].body | (.BusinessServices[0].tenantId + \" \" + ((tostring|contains(\"notification\"))|tostring))")"
check "E6 Kafka: root user payload" \
  "$(jq -cS -n --arg t $KAFKA_TENANT '{userName:("admin@"+$t+".org"),emailId:("admin@"+$t+".org"),mobileNumber:"9999999999",active:true,name:"Kafka Tenant",type:"EMPLOYEE",tenantId:$t,roles:[{code:"SUPERUSER",tenantId:$t}]}')" \
  "$(q "[.[] | select(.path==\"/user/users/_createnovalidate\" and .body.user.tenantId==\"$KAFKA_TENANT\")][0].body.user | del(.. | nulls)" | jq -cS .)"
check "E7 Kafka: OTP payload" "$(jq -cS -n --arg t $KAFKA_TENANT '{mobileNumber:null,tenantId:$t,type:"LOGIN",userType:"EMPLOYEE",userName:("admin@"+$t+".org")}')" \
  "$(q "[.[] | select(.path==\"/user-otp/v1/_send\" and .body.otp.tenantId==\"$KAFKA_TENANT\")][0].body.otp" | jq -cS .)"
KAFKA_ATTEMPTS=$(q "[.[] | select(.path==\"/user-otp/v1/_send\" and .body.otp.tenantId==\"$KAFKA_TENANT\")] | length")
# tracer's KafkaConsumerErrorHandler overrides DefaultErrorHandler.handleRemaining and, with
# tracer.errorsPublish=false, does nothing (no seek), so the failed record is not redelivered and
# its offset is committed.
check "E8 Kafka: the failing record (missing WelcomeEmail.HTML) is delivered once, not retried" 1 "$KAFKA_ATTEMPTS"
check "E9 Kafka: no HRMS / Elasticsearch calls (flow stops at the welcome mail)" 0 \
  "$(q "[.[] | select((.path|test(\"egov-hrms|_bulk\")) and (.body|tostring|contains(\"$KAFKA_TENANT\")))] | length")"
check "E10 Kafka: no NotificationRouting/Template rows reach mdms-v2 (unexpanded {schemaCode}, pre-existing)" 0 \
  "$(q "[.[] | select((.path|test(\"Notification(Routing|Template)\")) and (.body|tostring|contains(\"$KAFKA_TENANT\")))] | length")"
# With tracer.errorsPublish=false the tracer handler drops the failed record without logging it.
check "E11 Kafka: the dropped record leaves no error in the log (tracer handler is silent)" no \
  "$(docker logs "$APP" 2>&1 | grep -q 'WelcomeEmail.HTML' && echo yes || echo no)"
docker exec "$RP" rpk group describe TenantManagement > "$OUT/group-after.txt" 2>&1
check "E12 Kafka: offset committed past the record (lag 0)" 0 \
  "$(awk '$1=="TOTAL-LAG" {print $2}' "$OUT/group-after.txt")"
check "E13 Kafka: no welcome email published" 0 \
  "$(docker exec "$RP" rpk topic describe egov.core.notification.email -p 2>/dev/null | awk 'NR>1 {s+=$NF} END {print s+0}')"

# ---------------------------------------------------------------- F. resources
RSS_KB=$(docker exec "$APP" sh -c 'grep VmRSS /proc/1/status' | awk '{print $2}')
HWM_KB=$(docker exec "$APP" sh -c 'grep VmHWM /proc/1/status' | awk '{print $2}')
JAVA_VERSION=$(docker exec "$APP" java -version 2>&1 | head -1)

# ---------------------------------------------------------------- G. production profile logging (tracer's logback-spring.xml)
PUBLISH=()
run_app "$APP-prod" "-Xmx256m" --spring.profiles.active=production --spring.kafka.bootstrap-servers=$RP:9092 \
  --server.port=8080 --egov.mdms.host=$STUB_INTERNAL
PROD_OK=no
for i in $(seq 1 120); do
  if docker logs "$APP-prod" 2>&1 | grep -q 'Started DefaultDataHandlerApplication'; then PROD_OK=yes; break; fi
  [ "$(docker inspect -f '{{.State.Running}}' "$APP-prod" 2>/dev/null)" != "true" ] && break
  sleep 0.5
done
docker logs "$APP-prod" > "$OUT/app-prod.log" 2>&1
check "G1 production profile: service starts" yes "$PROD_OK"
check "G2 production profile: the Started line is a JSON log event" "INFO" \
  "$(grep 'Started DefaultDataHandlerApplication' "$OUT/app-prod.log" | head -1 | jq -r '.level' 2>/dev/null)"
docker rm -f "$APP-prod" > /dev/null 2>&1

# ---------------------------------------------------------------- summary
{
  echo "image: $IMAGE"
  echo "jar: ${JAR:-(none: service image, start.sh)}"
  echo "java: $JAVA_VERSION"
  echo "checks: $((PASS + FAIL)) run, $PASS passed, $FAIL failed"
  echo "startup: spring 'Started ... in' ${SPRING_SECONDS}s; container start to /health 200 ${WALL_SECONDS}s"
  echo "rss after all flows: $((RSS_KB / 1024)) MiB (peak VmHWM $((HWM_KB / 1024)) MiB), heap -Xmx256m"
  echo "kafka deliveries of the failing record: $KAFKA_ATTEMPTS"
  echo "journal requests: $(q length)"
  echo "suite wall time: $(( $(date +%s) - SUITE_START_S ))s"
} | tee "$OUT/summary.txt" >&2
[ "$FAIL" -eq 0 ]
