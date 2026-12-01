# digit-config-service black-box suite

Runs the built service jar as a real process and checks it from the outside with `curl`,
`jq`, `psql` and WireMock's request journal. It does not depend on the Java or Spring
version inside the jar, so the same suite can be run before and after a platform upgrade
and the results compared check by check.

## Run

```bash
# the jar on a JDK image (java -jar), from backend/digit-config-service after `mvn package`:
./blackbox/run.sh <jdk-image> <jar-path> [out-dir]
./blackbox/run.sh eclipse-temurin:25-jre target/digit-config-service-1.0.0.jar /tmp/bb

# the service image exactly as CI builds it (build/maven/Dockerfile), from the repo root:
docker build --build-arg WORK_DIR=backend/digit-config-service -f build/maven/Dockerfile -t config-service:local .
backend/digit-config-service/blackbox/run.sh --image config-service:local /tmp/bb-image
```

In image mode the container runs the image's own `start.sh` with the same environment and
`JAVA_OPTS`, and the suite also checks that `wget` inside the container reaches `/health`
(the compose healthcheck's tool).

Exit code 0 means every check passed. Needs `docker`, `curl` and `jq` (1.6+) on the host.

## What it starts

| Container        | Image                         | Memory cap | Purpose                                           |
|------------------|-------------------------------|------------|---------------------------------------------------|
| `cfg-bb-pg`      | `postgres:15-alpine`          | 512m       | the service database (fresh, empty)               |
| `cfg-bb-stub`    | `wiremock/wiremock:3.13.1`    | 256m       | MDMS v2 schema search and egov-enc-service        |
| `cfg-bb-svc`     | `<jdk-image>` + the jar, or the service image | 1g | the service, `-Xms128m -Xmx384m`         |

All three share the network `cfg-bb-net`. The service is published on `127.0.0.1:41310`
and the stub's admin API on `127.0.0.1:41311`. Everything is removed on exit, also on
failure. The stub mappings are in `stubs/mappings/`.

Overrides (environment): `BB_PREFIX` (container/network name prefix), `BB_SVC_PORT`,
`BB_STUB_PORT`, `BB_PG_IMAGE`, `BB_STUB_IMAGE`, `BB_JAVA_OPTS`, and `BB_DOCKER_ARGS`
(extra `docker run` arguments for the service container, split on whitespace). For example,
to run with the OpenTelemetry Java agent that docker compose attaches:

```bash
BB_DOCKER_ARGS="-v $PWD/../../local-setup/otel/opentelemetry-javaagent.jar:/otel/agent.jar:ro -e OTEL_TRACES_EXPORTER=logging -e OTEL_METRICS_EXPORTER=none -e OTEL_LOGS_EXPORTER=none" \
BB_JAVA_OPTS="-Xms128m -Xmx384m -javaagent:/otel/agent.jar" \
  ./blackbox/run.sh eclipse-temurin:25-jre target/digit-config-service-1.0.0.jar /tmp/bb-otel
```

## What it checks

The service is started twice against the same database.

**Phase A** (MDMS validation on, encryption off, as in docker compose):

- the embedded Flyway applies `V20260302000000__create_eg_config_data.sql` to the empty
  database: history row, column names/types/nullability, all 7 indexes;
- `_create`: 201, full response shape (key sets, explicit `"pagination": null`,
  `ResponseInfo` echo, UUID id, audit fields as numbers), unique identifier computed from
  the schema's `x-unique`, the stored row and its JSONB, and the exact MDMS request
  (URL, body with the state-level tenant, `Content-Type`, `Accept`);
- duplicate (400 `DUPLICATE_RECORD`), JSON-schema violations (400 `INVALID_DATA*` with
  everit messages), unknown schema (400 `CFG_SCHEMA_NOT_FOUND`), MDMS 500
  (400 `MDMS_VALIDATION_FAILED`, with exactly the Spring Boot 3 message: status, reason and
  body of the MDMS reply, no MDMS URL); rejected requests store nothing;
- `_search`: exact-tenant match, schema code, ids, unique identifiers, `isActive`,
  JSONB containment (scalar, nested object, array, boolean, number), newest-first order,
  limit/offset, `pagination` (default limit from `CONFIG_DEFAULT_LIMIT`);
- `_resolve`: `pg.citya` -> `pg` -> `*` fallback, three-level tenants, single and
  multi-key criteria, inactive rows skipped, 400 `CONFIG_NOT_RESOLVED`;
- `_update`: identity (tenant, schema code, unique identifier) kept from the stored row
  even when the request tries to change it, creator kept, editor recorded, row and JSONB
  updated; unknown id and missing id errors; re-creating over an inactive row hits the
  primary key (500);
- request validation (400 `INVALID_FIELD` with `field: message`), the error-body shape,
  framework errors through the catch-all handler (malformed JSON, wrong method,
  unsupported content type: 500 `INTERNAL_SERVER_ERROR`);
- JSON fidelity through JSONB: a 2^53+1 integer, decimals, unicode, escaped characters,
  nulls, empty containers, date-like strings; unknown request fields ignored.

**Phase B** (restart with encryption on, as in the Helm chart):

- restart over the migrated schema leaves the Flyway history unchanged;
- `x-security` fields are sent to `_encrypt` in schema order with the state tenant, the
  ciphertext is stored, no plaintext secret is left in the row;
- `_search` and `_resolve` call `_decrypt` with a raw JSON array and return plaintext;
  a credentials map comes back as an object;
- `_update` re-encrypts; an encryption-service 500 fails the create
  (400 `ENCRYPTION_HTTP_ERROR`) and stores nothing;
- every request the service sent matched a stub mapping.

## Output

`<out-dir>/checks.tsv` (one line per check: result, phase, name, detail),
`summary.txt` (counts plus startup time and RSS), `metrics.tsv`, `service-A.log`,
`service-B.log`, and every request/response under `resp/`.

Startup time is measured from `docker run` to the first 200 from `/config-service/health`;
RSS is `VmRSS` of the JVM (PID 1 in the container) right after startup and after each
phase.
