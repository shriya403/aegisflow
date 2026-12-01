FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
COPY backend/pom.xml backend/pom.xml
COPY worker/pom.xml worker/pom.xml
COPY backend/src backend/src
COPY worker/src worker/src
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp package -DskipTests

FROM eclipse-temurin:21-jre-alpine AS backend
WORKDIR /app
COPY --from=build /src/backend/target/backend-1.0.0.jar app.jar
USER 10001:10001
EXPOSE 8090
ENTRYPOINT ["java","-XX:MaxRAMPercentage=65","-jar","app.jar"]

FROM eclipse-temurin:21-jre-alpine AS worker
WORKDIR /app
COPY --from=build /src/worker/target/worker-1.0.0.jar app.jar
ENV WORKER_HEALTH_FILE=/tmp/worker.health
USER 10001:10001
ENTRYPOINT ["java","-XX:MaxRAMPercentage=65","-jar","app.jar"]
