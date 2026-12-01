#!/bin/bash
# Infrastructure helpers for the pgr-services black-box suite. Sourced by run.sh.
# Everything is named $BB_PREFIX-* (default pgr-bb-*) and is removed by bb_down.

BB_PREFIX=${BB_PREFIX:-pgr-bb}
BB_NET="$BB_PREFIX-net"
BB_PG="$BB_PREFIX-pg"
BB_RP="$BB_PREFIX-rp"
BB_STUB="$BB_PREFIX-stub"
BB_SVC="$BB_PREFIX-svc"
# Host ports for the service and the stub admin API; override if they are taken.
BB_SVC_PORT=${BB_SVC_PORT:-41080}
BB_STUB_PORT=${BB_STUB_PORT:-41003}
BB_PG_IMAGE=${BB_PG_IMAGE:-postgres:16-alpine}
BB_RP_IMAGE=${BB_RP_IMAGE:-egovio/redpanda:v24.1.1}
BB_STUB_IMAGE=${BB_STUB_IMAGE:-wiremock/wiremock:3.13.1}

BB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SVC_URL="http://127.0.0.1:$BB_SVC_PORT/pgr-services"
STUB_ADMIN="http://127.0.0.1:$BB_STUB_PORT/__admin"

log() { printf '[bb %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

bb_down() {
  for c in "$BB_SVC" "$BB_STUB" "$BB_RP" "$BB_PG"; do
    docker rm -f "$c" >/dev/null 2>&1 || true
  done
  docker network rm "$BB_NET" >/dev/null 2>&1 || true
}

psql_q() { docker exec -i "$BB_PG" psql -U postgres -d pgr -v ON_ERROR_STOP=1 -qtAX "$@"; }

wait_for() { # wait_for <seconds> <description> <command...>
  local secs=$1 what=$2; shift 2
  local i
  for ((i = 0; i < secs; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  log "timed out after ${secs}s waiting for $what"
  return 1
}

bb_infra_up() {
  docker network create "$BB_NET" >/dev/null
  docker run -d --name "$BB_PG" --network "$BB_NET" --memory=512m \
    -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=pgr "$BB_PG_IMAGE" >/dev/null
  docker run -d --name "$BB_RP" --network "$BB_NET" --memory=1g "$BB_RP_IMAGE" \
    redpanda start --smp 1 --memory 512M --overprovisioned --node-id 0 --check=false \
    --kafka-addr PLAINTEXT://0.0.0.0:9092 --advertise-kafka-addr "PLAINTEXT://$BB_RP:9092" \
    --set redpanda.auto_create_topics_enabled=true >/dev/null
  docker run -d --name "$BB_STUB" --network "$BB_NET" --memory=256m -p "127.0.0.1:$BB_STUB_PORT:8080" \
    -v "$BB_DIR/stubs:/home/wiremock:ro" "$BB_STUB_IMAGE" \
    --disable-banner --global-response-templating --max-request-journal-entries 5000 >/dev/null

  wait_for 60 postgres docker exec "$BB_PG" pg_isready -U postgres -d pgr || return 1
  wait_for 30 "postgres accepting queries" psql_q -c 'select 1' || return 1
  wait_for 60 redpanda docker exec "$BB_RP" rpk cluster health --exit-when-healthy || return 1
  wait_for 60 wiremock curl -sf "$STUB_ADMIN/mappings" || return 1

  psql_q < "$BB_DIR/sql/external-tables.sql" || return 1
  local t
  for t in save-pgr-request update-pgr-request inbox-pgr-events complaints.domain.events \
           save-hrms-employee update-hrms-employee pgr-escalation-events pgr-migration; do
    docker exec "$BB_RP" rpk topic create "$t" -p 1 -r 1 >/dev/null || return 1
  done
}

# bb_svc_up <image> [<jar>]: starts the service pointed at the stub for every egov HTTP
# dependency, with the app's own Flyway enabled.
#   with a jar:    <image> is a JDK image; runs `java -jar` on the mounted jar.
#   without a jar: <image> is the service image (build/maven/Dockerfile); runs the image's own
#                  CMD (start.sh) with JAVA_OPTS for the heap and the settings below passed as
#                  SPRING_APPLICATION_JSON, which Spring Boot reads like command-line properties.
bb_svc_up() {
  local image=$1 jar=${2:-} stub="http://$BB_STUB:8080"
  local args=(
    --spring.datasource.url="jdbc:postgresql://$BB_PG:5432/pgr" \
    --spring.datasource.username=postgres --spring.datasource.password=postgres \
    --spring.flyway.enabled=true --spring.flyway.table=pgr_services_schema \
    --spring.flyway.baseline-on-migrate=true --spring.flyway.out-of-order=true \
    --spring.flyway.validate-on-migrate=false \
    --spring.kafka.bootstrap-servers="$BB_RP:9092" --kafka.config.bootstrap_server_config="$BB_RP:9092" \
    --egov.mdms.host="$stub" --egov.user.host="$stub" --egov.idgen.host="$stub/" \
    --egov.workflow.host="$stub" --egov.hrms.host="$stub" --egov.localization.host="$stub" \
    --egov.url.shortner.host="$stub" --egov.boundary.host="$stub/" --egov.accesscontrol.host="$stub" \
    --egov.enc.host="$stub" --egov.gateway.host="$stub" \
    --pgr.visibility.enabled=true \
    --pgr.dashboard.refresh.enabled=true --pgr.dashboard.refresh.interval.ms=4000 \
    --pgr.onboarding.runner.enabled=false \
    "${BB_EXTRA_ARGS[@]}"
  )
  if [ -n "$jar" ]; then
    docker run -d --name "$BB_SVC" --network "$BB_NET" --memory=1g -p "127.0.0.1:$BB_SVC_PORT:8280" \
      -v "$jar:/app/app.jar:ro" --entrypoint java "$image" \
      "-Xmx${BB_XMX:-384m}" -jar /app/app.jar "${args[@]}" >/dev/null
  else
    docker run -d --name "$BB_SVC" --network "$BB_NET" --memory=1g -p "127.0.0.1:$BB_SVC_PORT:8280" \
      -e JAVA_OPTS="-Xmx${BB_XMX:-384m}" -e SPRING_APPLICATION_JSON="$(args_to_json "${args[@]}")" \
      "$image" >/dev/null
  fi
}

# args_to_json --a.b=1 --c=x ... -> {"a.b":"1","c":"x"}
args_to_json() {
  printf '%s\n' "$@" | jq -R -n '[inputs | ltrimstr("--") | capture("^(?<k>[^=]+)=(?<v>.*)$")
    | {(.k): .v}] | add'
}
