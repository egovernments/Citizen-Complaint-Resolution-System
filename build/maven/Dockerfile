# Synced with egovernments/Digit-Core-Private build/maven/Dockerfile, with three
# deliberate differences:
# - the runtime stage applies Ubuntu security updates and removes pebble (see there),
#   so the Trivy image gate does not wait on the upstream Temurin digest;
# - we keep start.sh as the entrypoint so JAVA_OPTS / JAVA_ARGS /
#   JAVA_ENABLE_DEBUG (set by our Helm charts and compose files, e.g.
#   -Dspring.profiles.active=monitoring) keep working;
# - unit tests still run during the image build (no -DskipTests). No other CI
#   job runs these services' tests; skipping them here was declined in #2743.

# ──────────────── BUILD STAGE ────────────────
FROM maven:3.9-eclipse-temurin-17 AS build
ARG WORK_DIR
WORKDIR /app

# Copy project files
COPY ${WORK_DIR}/pom.xml ./pom.xml
COPY ${WORK_DIR}/src ./src

# Build the project
RUN mvn -B -f /app/pom.xml package

# ─────────────── RUNTIME STAGE ───────────────
# Java4Shell (CVE-2026-114938): distroless java17 (JDK 17.0.18) is unpatched; use Temurin 17 JRE floating on the minor line (auto-patches on rebuild, currently >= 17.0.21.1), keep non-root
FROM eclipse-temurin:17-jre
# Pull Ubuntu security fixes the upstream digest has not picked up yet (e.g. libc6,
# passwd/login.defs), and drop pebble: Canonical's service manager ships as a loose Go
# binary (owned by no package, so apt cannot patch it), its Go stdlib carries CVEs,
# and nothing here runs it - the entrypoint is start.sh.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
 && rm -rf /var/lib/apt/lists/* /usr/bin/pebble /var/lib/pebble \
 && install -d -o 65532 -g 0 -m 0775 /opt/egov

WORKDIR /opt/egov

# Copy artifact from the build stage
COPY --from=build /app/target/*.jar ./application.jar
COPY --chmod=0755 build/maven/start.sh ./start.sh

# Preserve the distroless nonroot uid (65532) dropped by the fuller Temurin base
USER 65532:65532

ENTRYPOINT ["/opt/egov/start.sh"]
