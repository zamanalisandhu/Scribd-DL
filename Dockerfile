# Scribd Downloader API: Spring Boot + headless Google Chrome.
# Runs on a 512 MB free host (Render) up to a large VPS; memory settings scale with the machine.

# Stage 1: build the jar
FROM maven:3.9.6-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q clean package -DskipTests

# Stage 2: runtime with Google Chrome and fonts
FROM eclipse-temurin:21-jre
WORKDIR /app

# Fonts: Liberation/DejaVu for Latin text, Noto for Hindi, Urdu, Arabic, Bengali and other scripts
# used when a document's own fonts do not cover a character.
RUN apt-get update && apt-get install -y --no-install-recommends \
        wget gnupg ca-certificates \
        fonts-liberation fonts-dejavu-core fonts-noto-core \
    && wget -q -O - https://dl.google.com/linux/linux_signing_key.pub | gpg --dearmor -o /etc/apt/trusted.gpg.d/google.gpg \
    && echo "deb [arch=amd64] http://dl.google.com/linux/chrome/deb/ stable main" > /etc/apt/sources.list.d/google-chrome.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends google-chrome-stable \
    && test -x /usr/bin/google-chrome-stable \
    && rm -rf /var/lib/apt/lists/*
# Keep wget installed: the google-chrome-stable package depends on it, so removing wget removes Chrome too.

ENV PORT=8080 \
    DBUS_SESSION_BUS_ADDRESS=disabled:
EXPOSE 8080

RUN mkdir -p cache && useradd --create-home --uid 10001 app && chown app /app/cache
USER app

COPY --from=build /app/target/scribd-downloader-*.jar app.jar

# Java takes at most 40% of the container's memory; the rest is left for Chrome.
# (512 MB host: ~200 MB heap. 4 GB VPS: ~1.6 GB heap.)
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=40", "-XX:InitialRAMPercentage=10", "-XX:+UseSerialGC", \
            "-XX:MaxMetaspaceSize=128m", "-Xss512k", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
