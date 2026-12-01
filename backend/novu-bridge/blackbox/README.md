# novu-bridge black-box suite

Runs the real service jar against real Postgres and Redpanda, with every HTTP dependency stubbed
by WireMock, and checks what a caller, a producer and the database can see: HTTP status codes and
bodies, ledger rows, produced Kafka records, and the exact requests sent to Novu and the egov
services. It does not depend on the Java or Spring version inside the jar, so the same suite can be
run unchanged before and after a framework upgrade and the two results compared.

```bash
# the jar on a JDK image (java -jar), e.g. after `mvn package` in backend/novu-bridge:
./run.sh <jdk-image> <jar> [out-dir]
./run.sh eclipse-temurin:25-jre ../target/novu-bridge-1.1.0.jar /tmp/nb-bb

# the service image exactly as CI builds it (build/maven/Dockerfile), from the repo root:
docker build --build-arg WORK_DIR=backend/novu-bridge -f build/maven/Dockerfile -t novu-bridge:local .
backend/novu-bridge/blackbox/run.sh --image novu-bridge:local /tmp/nb-bb-image
```

In image mode the container runs the image's own `start.sh`, with the same environment as in jar
mode plus `JAVA_OPTS` (`BB_JAVA_OPTS`, default `-Xmx256m`), and the suite also checks that the
image's `wget` reaches `/health` from inside the container, which is what the Ansible deploy does.

Needs `docker`, `curl` and `jq` on the host, and these images: `postgres:15-alpine`,
`egovio/redpanda:v24.1.1` and `wiremock/wiremock:3.13.1`. The images can be overridden with
`BB_PG_IMAGE`, `BB_RP_IMAGE` and `BB_WIREMOCK_IMAGE`.

It creates the network `nb-bb-net` and the containers `nb-bb-{pg,rp,stub,svc}` (prefix:
`BB_PREFIX`). The service is published on host port 41180 and WireMock on 41181 (`BB_SVC_PORT`,
`BB_STUB_PORT`). Each container has a memory cap: the service 1 GB, Postgres 512 MB, Redpanda 1 GB
(`--smp 1 --memory 512M --overprovisioned`) and WireMock 256 MB. All of them are removed on exit,
pass or fail. Set `KEEP=1` to leave them running.

Exit status 0 means every check passed, apart from the known failures marked XFAIL (below). A
known failure that starts passing (XPASS) fails the run, so it gets turned back into a plain check.
The output directory holds:

| File | Contents |
| --- | --- |
| `results.tsv` | one `PASS`/`FAIL`/`XFAIL` line per check, with the reason for each failure |
| `metrics.txt` | the image and Java version, time from `docker run` until `/health` is UP, Spring's own `Started ... in` line, and the service's RSS after startup and after the suite |
| `service.log` | the service log up to the last step; the final step adds only `service-tail.log` |
| everything else | the captured requests, responses, ledger rows and DLQ records the checks compared |

## What it checks

| Area | Checks |
| --- | --- |
| Startup | `/health` is UP; Flyway applied all six migrations; `nb_dispatch_log` and `nb_tenant_account` have the migrated columns and keys |
| HTTP | the published contract; 401 without a token; `_validate` with an employee token, after the token is introspected at egov-user; tracer's 400 bodies for malformed JSON and for an unknown path; delivery receipts, with a good and a bad secret; the Logs API |
| Kafka in | a rendered SMS envelope and an EMAIL envelope are SENT; a redelivery is not sent twice; refusals are REJECTED or SKIPPED; a core OTP SMS (national number, no tenant) is completed to E.164 and SENT; a thin PGR event is resolved from the `NOTIFICATIONS.*` masters, localized and SENT |
| Kafka out | the dead-letter records: their JSON and their `__TypeId__`-style headers |
| Outbound HTTP | the exact Novu subscriber and trigger bodies, the ApiKey header, the preference search, and the MDMS v2 channel-policy search |
| Failures | a record the listener cannot bind is dropped without blocking the next; every input partition is committed (lag 0); then, as the last step, a record that is not JSON |

The record that is not JSON runs last because, on the code as found (tracer's
`HashMapDeserializer` and no `ErrorHandlingDeserializer`), it wedges its partition and the
consumer's other topics. The consumer then logs a stack trace on every poll, which is tens of
thousands of lines a second. Checks C31 and C32 therefore fail. That is a known, pre-existing bug
(the same on Spring Boot 3.2 and 4.2), so they are reported as XFAIL: visible in every run, not
counted as a failure, and failing the run as XPASS once the bug is fixed.

The unknown-path body (C11) carries Spring Framework 7's message, `No static resource … for
request '…'.`; Spring 6 ended at `No static resource ….`

The expected payloads in `expected/` were captured from a run of the unchanged service (Spring
Boot 3.2.2 on Java 17) and reviewed by hand. `fixtures/` holds the events and requests the suite
sends, and `stubs/mappings/` holds the WireMock stubs for Novu, egov-user, user-preferences,
MDMS v2 and localization.
