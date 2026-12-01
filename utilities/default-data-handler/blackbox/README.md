# default-data-handler black-box suite

Runs the built jar as a real process and checks it only from the outside: over HTTP, over Kafka,
and through the requests it sends to the egov services it seeds. It uses bash, curl, jq and docker
only, so the same suite runs unchanged against a jar built with any Java or Spring Boot version.

```bash
# the jar on a JDK image (java -jar), from utilities/default-data-handler after `mvn package`:
blackbox/run.sh <jdk-image> <path-to-jar> [out-dir]
blackbox/run.sh eclipse-temurin:25-jre target/default-data-handler-1.0.0.jar /tmp/ddh-bb

# the service image exactly as CI builds it (build/maven/Dockerfile), from the repo root:
docker build --build-arg WORK_DIR=utilities/default-data-handler -f build/maven/Dockerfile -t default-data-handler:local .
utilities/default-data-handler/blackbox/run.sh --image default-data-handler:local /tmp/ddh-bb-image
```

In image mode the container runs the image's own `start.sh` with `JAVA_OPTS` for the heap and the
suite's settings passed as `SPRING_APPLICATION_JSON`; the suite also checks that `wget` inside the
container reaches `/health` (A3). Needs Docker, bash 4+, curl and jq.

Exit code 0 means every check passed. `out-dir/checks.txt` lists each check as PASS/FAIL/SKIP,
`out-dir/summary.txt` has the counts, startup time and RSS, and `out-dir/journal.json` holds every
request the stub received. Set `BB_KEEP=1` to leave the containers running for debugging.

## What it starts

All containers and the network are named `ddh-bb-*` (`BB_PREFIX`) and removed on exit.

| Container | Image | Memory | Purpose |
|---|---|---|---|
| `ddh-bb-redpanda` | `egovio/redpanda:v24.1.1` | 1g (`--smp 1 --memory 512M --overprovisioned`) | Kafka for the `create-tenant` consumer |
| `ddh-bb-stub` | `wiremock/wiremock:3.13.1` | 256m | mdms-v2, localization, user, user-otp, hrms, workflow, tenant-management, config-service, boundary and Elasticsearch, all on one host (`mappings/`) |
| `ddh-bb-app` | the `<jdk-image>` argument, or the service image | 1g, `-Xmx256m` | the service under test, on host port 41401 (`BB_APP_PORT`) |

The stub is on host port 41402 (`BB_STUB_PORT`). Every egov host property points at the stub. The config-service
and indexer hosts keep the trailing `/` the shipped `application.properties` has.

## What it checks

Expected counts and payloads come from the seed files under `src/main/resources`, not from
hard-coded numbers, so adding a seed record does not break the suite.

- **A. Startup.** `/health` answers 200 with `status: UP`.
- **B. Scheduled seeding.** 10 s after start, `StartupSchemaAndMasterDataInitializer` seeds
  `default.tenant.id` (`bbstate`): every SchemaDefinition exactly as shipped, a limit-1 existence
  search per MDMS data file, every MDMS record (default and dev) at `/mdms-v2/v2/_create/<schemaCode>`,
  config-service data at a single-slash path, and localisation twice (default and dev path are the
  same glob). The forwarded RequestInfo is `requestInfo.json`.
- **C. `POST /tenant/new`.** 202 and the exact response body. Unknown request fields are ignored.
  Then every outbound call for the new tenant: schemas, existence searches with exact criteria,
  MDMS records as shipped, users from `User.json`, employees from `HRMS.json` and their password
  resets, localisation in batches of 100. The forwarded RequestInfo (with its null fields), the
  caller's `x-correlation-id` on synchronous calls and none on the async localisation, and that
  nothing else is called.
- **D. Error contract.** Status 400 and the exact tracer error body for validation errors, broken
  and mistyped JSON (Jackson 2 exception names), an empty body, a non-JSON content type, GET on a
  POST endpoint, an unknown path, and `/defaultdata/setup`. The unknown-path message is Spring Framework 7's
  (`No static resource nope for request '/default-data-handler/nope'.`; Spring 6 ended at `nope.`).
- **E. Kafka.** A `create-tenant` event (with a foreign `__TypeId__` header) is consumed: the call
  order and payloads for a root tenant, the fixed system user uuid in RequestInfo, the record
  delivered once, the offset committed, and no welcome mail published.
- **G. Production profile.** With `spring.profiles.active=production` the service starts and logs
  JSON through tracer's `logback-spring.xml`.
- **Resources.** `summary.txt` records Spring's "Started in" time, container start to first
  `/health` 200, and VmRSS/VmHWM of the java process after all flows.

## Behaviour this suite pins that is a defect today

These pass on the unmodified service on purpose. They pin current behaviour, so a change is visible.

- `POST /defaultdata/setup` always fails with `IO_EXCEPTION`, because `MDMS.json` is not shipped.
- `MdmsV2Util.createMdmsData` never sends: the configured URI ends in an unexpanded
  `{schemaCode}`, which RestTemplate rejects. The PGR notification rows, the TenantBoundary copy and
  `/defaultdata/setup` role-actions never reach mdms-v2.
- The `create-tenant` listener throws on the missing `WelcomeEmail.HTML` after the OTP call, so
  default employees and Elasticsearch records are never created. Tracer's error handler drops the
  record without logging it.
- `Tenant.parentId` is `@JsonIgnore`, so every event is treated as a root tenant.
- `kafka.consumer.config.auto_offset_reset=earliest` is not wired to the consumer, so it starts
  from the latest offset. The suite creates the topic and waits for the group before producing.
