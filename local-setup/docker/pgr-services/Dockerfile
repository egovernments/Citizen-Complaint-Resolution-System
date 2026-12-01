# Build stage (CI builds the image from build/maven/Dockerfile; same base images)
FROM maven:3.9.16-amazoncorretto-25 AS build
WORKDIR /app
COPY pom.xml .
# Download dependencies first (cached layer)
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn package -DskipTests -B

# Runtime stage
FROM amazoncorretto:25-alpine
# gcompat lets the JVM load glibc-linked native libraries on Alpine (musl). Kafka's snappy codec
# (snappy-java) ships only glibc builds: without it a snappy-compressed record cannot be
# decompressed and the consumer retries it forever. (The old amazoncorretto:17-alpine base had
# the same gap; zstd and lz4 already work on musl.)
RUN apk add --no-cache gcompat
WORKDIR /app
COPY --from=build /app/target/pgr-services-*.jar app.jar

# Default Spring Boot port
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
