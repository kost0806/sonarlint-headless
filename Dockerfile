# sonarlint-headless image. Normally built through docker-compose.yml (docker compose up -d --build).
# The base images are build arguments so that a registry mirror can be used, e.g.
#   --build-arg JDK_IMAGE=mirror.gcr.io/library/eclipse-temurin:21-jdk

ARG JDK_IMAGE=eclipse-temurin:21-jdk
ARG JRE_IMAGE=eclipse-temurin:21-jre
ARG NODE_IMAGE=node:22-bookworm-slim

FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY src/main src/main
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet installDist

# Node.js for the JS/TS/CSS analyzers.
FROM ${NODE_IMAGE} AS node

FROM ${JRE_IMAGE}
# git lists project files (honouring .gitignore). The projects are owned by the host user, not by root.
RUN apt-get update \
 && apt-get install -y --no-install-recommends git \
 && rm -rf /var/lib/apt/lists/* \
 && git config --system --add safe.directory '*'
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=build /src/build/install/sonarlint-headless /opt/sonarlint-headless
COPY docker/entrypoint.sh /usr/local/bin/sonarlint-headless-entrypoint

# Storage of the core (synchronized server data, plugins) and the port file.
VOLUME /data
# Healthy once the embedded server is up: the host writes the port file only then, and deletes it on exit.
HEALTHCHECK --interval=5s --timeout=3s --start-period=10m --retries=3 CMD test -s /data/port
ENTRYPOINT ["/usr/local/bin/sonarlint-headless-entrypoint"]
