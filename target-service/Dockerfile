# Build context is the repository root:
#   docker build -f target-service/Dockerfile -t demo-target .

FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml pom.xml
COPY target-service/pom.xml target-service/pom.xml
RUN cd target-service && mvn -B -q dependency:go-offline
COPY target-service/src target-service/src
RUN cd target-service && mvn -B -q -DskipTests -Dspotless.check.skip=true package

# Distroless: no shell, no package manager, runs as an unprivileged user (uid 65532).
FROM gcr.io/distroless/java21-debian12:nonroot
WORKDIR /app
COPY --from=build /build/target-service/target/target-service.jar /app/app.jar
USER nonroot
EXPOSE 8080
ENTRYPOINT ["/usr/bin/java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
