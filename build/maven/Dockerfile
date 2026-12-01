# Shared by every Maven service in build/build-config.yml (pgr-services, novu-bridge,
# digit-config-service, digit-user-preferences-service, default-data-handler). They all
# compile for Java 25 (Spring Boot 4.2), so both stages are Java 25.
FROM maven:3.9.16-amazoncorretto-25 AS build
ARG WORK_DIR
WORKDIR /app

# Copy project files
COPY ${WORK_DIR}/pom.xml ./pom.xml
COPY build/maven/start.sh ./start.sh
COPY ${WORK_DIR}/src ./src

# Build the project
RUN mvn -B -f /app/pom.xml package

# Runtime image – using a multi-arch base image. Alpine's busybox provides the `wget` that the
# compose healthchecks and the Ansible deploy run inside the container, and the /bin/sh
# start.sh runs under.
FROM amazoncorretto:25-alpine

# gcompat lets the JVM load glibc-linked native libraries on Alpine (musl). Kafka's snappy codec
# (snappy-java) ships only glibc builds: without it a snappy-compressed record cannot be
# decompressed and the consumer retries it forever. (The old amazoncorretto:17-alpine base had
# the same gap; zstd and lz4 already work on musl.)
RUN apk add --no-cache gcompat

WORKDIR /opt/egov

# Copy artifacts from the build stage
COPY --from=build /app/target/*.jar /app/start.sh /opt/egov/

# Ensure the start script has correct line endings and is executable. Alpine 3.24's busybox
# no longer links a `dos2unix` command, so sed strips the carriage returns.
RUN sed -i 's/\r$//' /opt/egov/start.sh && chmod +x /opt/egov/start.sh

# Verify architecture inside the container
RUN uname -m

CMD ["/opt/egov/start.sh"]
