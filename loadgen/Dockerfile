# Build context is the repository root:
#   docker build -f loadgen/Dockerfile -t canary-gate-loadgen .
# Runs the evaluation as a Cloud Run Job, so it does not depend on anyone's laptop staying awake.

# The jar is platform independent, so build it on the machine's own platform and only the small
# runtime stage is for the target platform (Cloud Run runs linux/amd64).
FROM --platform=$BUILDPLATFORM maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml pom.xml
COPY loadgen/pom.xml loadgen/pom.xml
RUN mvn -f loadgen/pom.xml -B -q dependency:go-offline
COPY loadgen/src loadgen/src
RUN mvn -f loadgen/pom.xml -B -q -DskipTests -Dspotless.check.skip=true package

# Distroless: no shell, no package manager, runs as an unprivileged user (uid 65532).
FROM gcr.io/distroless/java21-debian13:nonroot
WORKDIR /app
COPY --from=build /build/loadgen/target/loadgen.jar /app/loadgen.jar
# Numeric, so that an admission check can verify it is not root without resolving names.
USER 65532:65532
# The arguments (eval --controller ... --out /results/...) come from the Cloud Run Job.
ENTRYPOINT ["/usr/bin/java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/loadgen.jar"]
