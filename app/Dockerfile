# Multi-arch: every base image publishes linux/amd64 and linux/arm64. No platform is pinned.

FROM maven:3.9-eclipse-temurin-21 AS deps
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
# dependencies are baked into this layer so the test stage can run offline-ish and builds are cached
RUN ./mvnw -B -q dependency:go-offline

FROM deps AS build
COPY src src
RUN ./mvnw -B -q -DskipTests package

# Test stage: used by scripts/test.sh. Needs TEST_DB_URL (see compose.test.yaml).
FROM deps AS test
COPY src src
# Running the DB-free unit tests at build time also resolves surefire/test-only artifacts into this layer,
# so `scripts/test.sh` does not download them again on every run.
RUN ./mvnw -B -q test -Dtest='ResultEngineTest,RandomizedOracleTest' -Dsurefire.failIfNoSpecifiedTests=false
CMD ["./mvnw", "-B", "verify"]

FROM eclipse-temurin:21-jre AS runtime
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /build/target/app.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
