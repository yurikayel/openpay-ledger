FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /app

COPY gradlew gradle.properties build.gradle.kts settings.gradle.kts ./
COPY gradle ./gradle
COPY backend ./backend

# Strip client modules so the backend image builds without Android SDK / Node.
RUN grep -vE 'include\(":(shared|androidApp|desktopApp|webApp)"\)' settings.gradle.kts > settings.backend.kts \
    && mv settings.backend.kts settings.gradle.kts \
    && chmod +x gradlew \
    && ./gradlew :backend:installDist --no-daemon --no-configuration-cache

FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -S openpay && adduser -S openpay -G openpay
WORKDIR /app

COPY --from=build /app/backend/build/install/backend /app

USER openpay
EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=3s --start-period=15s --retries=5 \
    CMD wget -qO- http://127.0.0.1:8080/health >/dev/null || exit 1

ENTRYPOINT ["/app/bin/backend"]
