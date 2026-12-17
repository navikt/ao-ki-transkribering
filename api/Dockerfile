# Build from the repository root: docker build -f api/Dockerfile .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src/api
COPY api/gradlew api/settings.gradle.kts api/build.gradle.kts ./
COPY api/gradle gradle
RUN ./gradlew --no-daemon -q dependencies >/dev/null
COPY prompts /src/prompts
COPY api/src src
RUN ./gradlew --no-daemon -q bootJar

FROM gcr.io/distroless/java21-debian12:nonroot
WORKDIR /app
COPY --from=build /src/api/build/libs/app.jar app.jar
ENV TZ=Europe/Oslo
EXPOSE 8080 9091
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
