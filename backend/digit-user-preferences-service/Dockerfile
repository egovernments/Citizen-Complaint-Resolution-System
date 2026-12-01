# CI builds the image from build/maven/Dockerfile; this one uses the same base images.
# Build stage - maven image with JDK 25 (supports amd64 + arm64)
FROM maven:3.9.16-amazoncorretto-25 AS build

ARG WORK_DIR=.

WORKDIR /app

# Copy the project files
COPY ${WORK_DIR}/pom.xml ./pom.xml

COPY ${WORK_DIR}/src ./src
RUN mvn -B -f /app/pom.xml package -DskipTests

# Runtime stage - JRE 25 (supports amd64 + arm64). Alpine's busybox has the wget the
# HEALTHCHECK below uses.
FROM amazoncorretto:25-alpine

WORKDIR /opt/egov

COPY --from=build /app/target/*.jar /opt/egov/

RUN addgroup -S egov && adduser -S -G egov -s /bin/sh egov && \
    chown -R egov:egov /opt/egov

USER egov

EXPOSE 8080

# /health is served at the root, not under the API context path — see
# HealthController. Every probe for this service points at exactly this path.
# The port is read from the environment rather than hardcoded so the check
# still works when SERVER_PORT is overridden.
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD wget -qO- "http://localhost:${SERVER_PORT:-8080}/health" >/dev/null 2>&1 || exit 1

CMD ["sh", "-c", "java ${JAVA_OPTS:--Xmx192m -Xms192m} ${JAVA_ARGS} -jar /opt/egov/*.jar"]
