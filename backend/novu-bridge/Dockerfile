# CI builds the image from build/maven/Dockerfile; this one uses the same base images.
FROM maven:3.9.16-amazoncorretto-25 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM amazoncorretto:25-alpine
# gcompat lets the JVM load glibc-linked native libraries on Alpine (musl). Kafka's snappy codec
# (snappy-java) ships only glibc builds: without it a snappy-compressed record cannot be
# decompressed and the consumer retries it forever. (The old amazoncorretto:17-alpine base had
# the same gap; zstd and lz4 already work on musl.)
RUN apk add --no-cache gcompat
WORKDIR /app
COPY --from=builder /app/target/novu-bridge-*.jar /app/novu-bridge.jar
ENTRYPOINT ["java", "-jar", "/app/novu-bridge.jar"]
