# why: multi-stage build keeps build tooling (Maven, JDK) out of the final image
# so the runtime image is small and has a smaller attack surface.
# Stage 1: build the application jar.
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build
# why: copy the pom first so dependency resolution is cached across source changes;
# only a source change invalidates the dependency cache.
COPY app/pom.xml app/pom.xml
RUN mvn -q -DskipTests -f app/pom.xml dependency:go-offline
COPY app/src app/src
# why: tests run in the GitHub Actions "test" job, not inside the image build.
RUN mvn -q -DskipTests -f app/pom.xml package
# Stage 2: runtime — a small JRE image with only the application jar.
FROM eclipse-temurin:21-jre AS runtime
# why: run as a dedicated non-root user, UID 10001, per docs/contracts.md section 3.
# /usr/sbin/nologin means the account cannot be used for an interactive shell.
RUN groupadd -g 10001 paymentapi \
    && useradd -u 10001 -g 10001 -s /usr/sbin/nologin -M paymentapi
WORKDIR /app
# why: copy only the fat jar; no source, no build tools, no package manager in the final image.
COPY --from=build /build/app/target/payment-api-0.0.1-SNAPSHOT.jar app.jar
# why: a build-time assertion that the jar exists where ENTRYPOINT expects it.
# Without it, a wrong path only shows up as a crash loop once the container
# starts — long after the pipeline reported a successful build.
RUN test -f /app/app.jar
USER 10001
# why: the app listens on 8080 (SERVER_PORT) and kubelet probes it directly.
EXPOSE 8080
ENV SERVER_PORT=8080
# why: the absolute path matters. The COPY above is relative to WORKDIR (/app),
# so the jar lands at /app/app.jar; referencing /app.jar here made every
# container die with "Unable to access jarfile /app.jar" the moment it started.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
