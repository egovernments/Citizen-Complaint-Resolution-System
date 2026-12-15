# ──────────────── BUILD STAGE ────────────────
FROM maven:3.9-eclipse-temurin-17 AS build
ARG WORK_DIR
WORKDIR /app

# Copy project files
COPY ${WORK_DIR}/pom.xml ./pom.xml
COPY build/maven/start.sh ./start.sh
COPY ${WORK_DIR}/src ./src

# Build the project
RUN mvn -B -f /app/pom.xml package

# ─────────────── RUNTIME STAGE ───────────────
# Java4Shell (CVE-2026-114938): synced with Digit-Core build/maven/Dockerfile.
# Temurin 17 JRE floating on the minor line (auto-patches on rebuild,
# currently >= 17.0.21.1), run as non-root.
FROM eclipse-temurin:17-jre

WORKDIR /opt/egov

# Copy artifacts from the build stage
COPY --from=build /app/target/*.jar /app/start.sh /opt/egov/

# Strip CRLF line endings (no dos2unix on the Temurin base) and make executable
RUN sed -i 's/\r$//' /opt/egov/start.sh && chmod +x /opt/egov/start.sh

# Same non-root uid (65532) as Digit-Core's runtime image
USER 65532:65532

CMD ["/opt/egov/start.sh"]
