# syntax=docker/dockerfile:1

FROM node:22-bookworm AS ui
WORKDIR /ui
COPY ui/package.json ui/package-lock.json ./
RUN npm ci
COPY ui .
RUN npm run build

FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
COPY --from=ui /ui/dist/chainline-ui/browser ./src/main/resources/static
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends bash python3 \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --home-dir /app --shell /usr/sbin/nologin chainline \
    && mkdir -p /app/data /app/config \
    && chown -R chainline:chainline /app
WORKDIR /app
COPY --from=build /src/target/chainline-0.1.0.jar /app/chainline.jar
COPY config /app/config
RUN chown -R chainline:chainline /app
USER chainline
ENV CHAINLINE_CONFIG_DIR=/app/config
EXPOSE 43147
ENTRYPOINT ["java", "-jar", "/app/chainline.jar"]
