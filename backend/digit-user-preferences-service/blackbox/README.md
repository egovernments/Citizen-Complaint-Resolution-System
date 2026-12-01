# Black-box suite

`run.sh` starts the built jar as a real process against a real PostgreSQL and
checks it from outside with `curl`, `jq` and `psql` only. It knows nothing about
the Java or Spring Boot version that built the jar, so the same script judges a
build before and after a platform upgrade. It was written for the Java 17 /
Spring Boot 3.2 to Java 25 / Spring Boot 4.2 move and passed unchanged on both.

```bash
# the jar on a JDK image (java -jar), from backend/digit-user-preferences-service after `mvn package`:
blackbox/run.sh <jdk-image> <jar-path> [out-dir]
blackbox/run.sh eclipse-temurin:25-jre target/digit-user-preferences-service-2.0.0.jar /tmp/bb

# the service image exactly as CI builds it (build/maven/Dockerfile), from the repo root:
docker build --build-arg WORK_DIR=backend/digit-user-preferences-service -f build/maven/Dockerfile -t user-preferences:local .
backend/digit-user-preferences-service/blackbox/run.sh --image user-preferences:local /tmp/bb-image
```

In image mode the container runs the image's own `start.sh` with the same environment and
`JAVA_OPTS`, and the suite also checks the compose healthcheck command (`wget -qO- …/health`)
inside the container (check H5).

Requirements: Docker, `curl`, `jq`, and the JDK or service image plus `postgres:15-alpine`
already present locally (the script does not pull). The exit status is non-zero
if any check failed. Containers and the network are removed on exit, including
on failure.

The service has no Kafka, Redis, outbound HTTP or scheduled jobs, so PostgreSQL
is the only infrastructure and nothing is stubbed.

## What it checks

| Phase | Checks |
|---|---|
| 1. Startup | Starts on an empty database with the in-app Flyway on (the standalone mode of `docker-compose.yml`); `V20260205120000` lands in `digit_user_preferences_service_schema`; every column type and index of the migration exists. |
| 2. Health | `/health` is 200 and exactly `{"status":"UP","components":{"database":{"status":"UP"}}}`; not served under the API context path; `/info` exposed; `/env`, `/beans`, `/configprops`, `/loggers`, `/heapdump`, `/metrics` not exposed. |
| 3. Contract | Runs `../test_apis.sh` unchanged (141 assertions over the whole API contract). |
| 4. Rows | What an upsert writes: id, key, audit columns, epoch-millisecond times, the jsonb payload; an update rewrites the one row and keeps the creation audit; an explicit `null` payload is stored as jsonb `null`. |
| 5. Payload fidelity | A document holding a 20-digit integer, decimals, an exponent, unicode, escapes, nested nulls and empty containers survives the write, the jsonb column and the read back. |
| 6. Repeated writes | 12 creates and 12 updates in a row, past pgjdbc's `prepareThreshold`, where the `uuid`/`jsonb` casts used to fail; paging and newest-first order over them. |
| 7. Error bodies | 404, 405, 415 and 400 bodies from the real servlet container, in the DIGIT `Errors` shape. |
| 8. Database outage | With PostgreSQL stopped: `/health` is 503 DOWN, a write is a 500 `INTERNAL_ERROR` with the fixed message and no driver text. Both recover once it is back. |
| 9. Restart | SIGTERM stops the service inside the 30 s shutdown window; it restarts on the migrated database without re-migrating and serves the earlier rows. |
| 10. Go-era database | A database with the table and duplicate rows but no Flyway history: Flyway baselines it, the migration collapses the duplicates onto the lowest id and builds the unique index. |

## Output

`out-dir` receives:

- `checks.tsv`: one line per check (`id`, `PASS`/`FAIL`, description, detail).
- `summary.txt`: counts, startup time (from `docker run` to the first 200 on `/health`), the boot log's own "Started … in" line, process RSS and cgroup memory after the suite, and the stop time.
- `test_apis.out` and `test_apis.results`: the acceptance script's output.
- `service-*.log`: the service's log from each start.
- `snapshots/`: normalised response bodies (ids and timestamps removed) and the stored fidelity document. `diff -r` two runs' snapshot folders to compare builds byte for byte.

## Settings

All optional: `BB_PREFIX` (container and network name prefix, default `up-bb`),
`BB_PORT` (host port, default `41200`), `BB_PG_IMAGE` (default
`postgres:15-alpine`), `BB_JAVA_OPTS` (default `-Xms128m -Xmx384m`, the compose
stack's heap), `BB_SVC_USER` (run the service as this `uid:gid`, e.g. `10001:10001`
like the service's own Dockerfile; the jar must then be readable by it). The
service container is capped at 1 GB and PostgreSQL at 512 MB.
