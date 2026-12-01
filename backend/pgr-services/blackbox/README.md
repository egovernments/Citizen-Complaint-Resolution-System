# pgr-services black-box suite

Runs the built service jar exactly as a deployment does (`java -jar`) and checks it from the
outside. Nothing in the suite depends on the Java or Spring version: it is bash, curl, jq and
`docker exec` into Postgres (`psql`) and Redpanda (`rpk`). It was written to run unchanged before
and after the Java 25 / Spring Boot 4 migration.

## Run

Needs Docker, bash, curl and jq on the host. No Java or Maven.

```bash
# the jar on a JDK image (java -jar), e.g. after `mvn package` in backend/pgr-services:
./run.sh <jdk-image> <jar-path> [out-dir] [--record]
./run.sh eclipse-temurin:25-jre ../target/pgr-services-3.0.0.jar /tmp/bb-jar

# the service image exactly as CI builds it (build/maven/Dockerfile), from the repo root:
docker build --build-arg WORK_DIR=backend/pgr-services -f build/maven/Dockerfile -t pgr-services:local .
backend/pgr-services/blackbox/run.sh --image pgr-services:local /tmp/bb-image
```

In image mode the container runs the image's own `start.sh` with `JAVA_OPTS=-Xmx384m`, and the
settings the suite needs (database, Kafka, stub hosts) are passed as `SPRING_APPLICATION_JSON`.
It also checks the compose healthcheck command (`wget -qO- …/health`) inside the container.

Exit code 0 means every check passed. `out-dir` gets:

| file | what |
|---|---|
| `checks.tsv` | one line per check: `PASS`/`FAIL`/`INFO`, name, detail |
| `summary.txt` | pass / fail counts |
| `metrics.txt` | Java version, Spring's "Started PGRApp in N seconds", wall clock to a healthy `/health`, and the JVM's RSS after the workload |
| `actual/` | every response, Kafka record and outbound request the checks looked at, plus `*.diff` for a snapshot that differs |
| `svc.log`, `stub-journal.json` | service log and every HTTP call the service made |

`--record` rewrites `expected/*.json` from the current run. Only use it on the reference build,
and review the diff before keeping it. `BB_XMX` sets the service heap (default `384m`; the
deployments use 192m–384m).

`measure.sh <runs> <label>=<jdk-image>,<jar> | <label>=<service-image> ...` starts each build in
turn on the same infrastructure, runs a small fixed workload, and prints Spring's start time and
the JVM's RSS per run plus a median per build.

## What it starts

All containers and the network are named `pgr-bb-*` (set `BB_PREFIX` to change it) and are
removed on exit.

| container | image | memory |
|---|---|---|
| Postgres | `postgres:16-alpine` (the deployments run 16) | 512m |
| Redpanda | `egovio/redpanda:v24.1.1`, `--smp 1 --memory 512M --overprovisioned` | 1g |
| WireMock | `wiremock/wiremock:3.13.1`, mappings from `stubs/` | 256m |
| pgr-services | the given JDK image, `java -Xmx384m -jar`; or the service image | 1g |

Host ports: 41080 (service) and 41003 (WireMock admin); set `BB_SVC_PORT` / `BB_STUB_PORT` to
use others. The service gets its own Flyway turned on
(`spring.flyway.enabled=true`, table `pgr_services_schema`, as `docker-compose.db-migrations.yml`
does). The analytics views read tables other services own, so `sql/external-tables.sql` (DDL only,
from `local-setup/db/full-dump.sql`) is created first. After Flyway, `sql/seed.sql` adds two
complaints and their workflow rows, as egov-persister and egov-workflow-v2 would have.

Every egov HTTP dependency points at the stub: MDMS v1, boundary-service, egov-user (search and
create), egov-idgen, egov-workflow-v2 (business service, transition, process search), HRMS,
accesscontrol, URL shortener. A catch-all mapping answers anything unstubbed with a 404 and a
`BB_UNSTUBBED` error code, so a new outbound call shows up as a failure.

## What it checks

- **Boot:** health is `UP`; Spring's start time and RSS are recorded.
- **Flyway:** every `db/migration/main` script applied and succeeded; the six materialized views
  and the pgr tables exist.
- **Create (citizen):** response fields, outbound calls (URL, `Content-Type`, `Accept`, a
  `Content-Length` equal to the body and no chunking, tracer's `x-correlation-id`, and the body),
  `save-pgr-request` and `inbox-pgr-events` records with the `__TypeId__` header, and the
  `complaints.domain.events` thin event that the notification consumer derives from them.
- **Create (employee for a new citizen):** user search by mobile number, then `_createnovalidate`
  with the expected user.
- **Errors:** missing field, `@SafeHtml`, `@Max`, truncated JSON, wrong JSON type, wrong media
  type, query type mismatch, unknown path and a disabled inbox scope: each with status, error
  code and full error body.
  The unknown-path message is Spring Framework 7's wording (`No static resource v2/… for request
  '/pgr-services/v2/…'.`); Spring 6 ended at `No static resource v2/….`
- **Search, count, plainsearch, sort order**, and **case-insensitive request keys**.
- **Update:** a citizen reopens a resolved complaint; the workflow transition body and the
  `update-pgr-request` record are checked.
- **Employee context:** HRMS read through the tracer RestTemplate into a Jackson 2 `JsonNode`.
- **HRMS projection consumer:** a snappy-compressed `save-hrms-employee` record becomes an
  `eg_pgr_hrms_projection` row (on the Alpine image this needs `gcompat`: snappy-java's native library is glibc-only).
- **Scheduled dashboard refresh** (interval cut to 4 s): `complaint_events`, `complaint_facts`
  and `complaint_open_state_daily` fill in, and `/v2/dashboard` returns the KPIs with its
  `Cache-Control` header.
  `avg_resolution_days` is checked against the value worked out from the seeded creation time and
  the resolution time the suite sets, so the snapshot does not depend on the day it runs.

Snapshots (`expected/*.json`) are compared after `normalize.jq` replaces generated ids and clock
readings, with keys sorted. Fixed ids from the fixtures and stubs are kept.
