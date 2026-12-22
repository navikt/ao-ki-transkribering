# Build from the repository root: docker build -f api/Dockerfile .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src/api
COPY api/gradlew api/settings.gradle.kts api/build.gradle.kts ./
COPY api/gradle gradle
RUN ./gradlew --no-daemon -q dependencies >/dev/null
COPY prompts /src/prompts
COPY api/src src
RUN ./gradlew --no-daemon -q bootJar

# ffmpeg decodes uploads and recordings, like the Python image. Distroless has no package manager.
FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache ffmpeg && adduser -D -u 10001 app
WORKDIR /app
COPY --from=build /src/api/build/libs/app.jar app.jar
ENV TZ=Europe/Oslo
USER 10001:10001
EXPOSE 8080 9091
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
