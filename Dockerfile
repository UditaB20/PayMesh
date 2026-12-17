# Multi-stage build shared by both services: docker build --build-arg MODULE=orchestrator|psp-simulator
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN ./gradlew --version --no-daemon
COPY orchestrator ./orchestrator
COPY psp-simulator ./psp-simulator
ARG MODULE
RUN ./gradlew :${MODULE}:bootJar --no-daemon -x test

FROM eclipse-temurin:25-jre
ARG MODULE
WORKDIR /app
COPY --from=build /src/${MODULE}/build/libs/${MODULE}.jar /app/app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
