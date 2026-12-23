# Build context is the repository root:
#   docker build -f target-service/Dockerfile -t demo-target .

# The jar is platform independent, so build it on the machine's own platform and only the small
# runtime stage is for the target platform (Cloud Run runs linux/amd64).
FROM --platform=$BUILDPLATFORM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml pom.xml
COPY target-service/pom.xml target-service/pom.xml
RUN mvn -f target-service/pom.xml -B -q dependency:go-offline
COPY target-service/src target-service/src
RUN mvn -f target-service/pom.xml -B -q -DskipTests -Dspotless.check.skip=true package

# Distroless: no shell, no package manager, runs as an unprivileged user (uid 65532).
FROM gcr.io/distroless/java21-debian13:nonroot
WORKDIR /app
COPY --from=build /build/target-service/target/target-service.jar /app/app.jar
# Numeric, so that an admission check can verify it is not root without resolving names.
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/usr/bin/java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
