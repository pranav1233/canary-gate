# Build context is the repository root:
#   docker build -f controller/Dockerfile -t canary-gate-controller .

FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml pom.xml
COPY controller/pom.xml controller/pom.xml
RUN cd controller && mvn -B -q dependency:go-offline
COPY controller/src controller/src
RUN cd controller && mvn -B -q -DskipTests -Dspotless.check.skip=true package

# Distroless: no shell, no package manager, runs as an unprivileged user (uid 65532).
FROM gcr.io/distroless/java21-debian12:nonroot
WORKDIR /app
COPY --from=build /build/controller/target/controller.jar /app/app.jar
USER nonroot
EXPOSE 8080
# The profile is set by Terraform (SPRING_PROFILES_ACTIVE=gcp) on Cloud Run.
ENTRYPOINT ["/usr/bin/java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
