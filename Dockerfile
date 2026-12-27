FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -DskipTests -Dmaven.test.skip=true package && cp target/fluia-backend.jar /app.jar

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S fluia && adduser -S -G fluia fluia
COPY --from=build /app.jar /app/fluia.jar
USER fluia
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError -Djava.awt.headless=true"
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=4s --start-period=60s --retries=6 CMD wget -qO- http://127.0.0.1:8080/actuator/health | grep -q '"UP"'
ENTRYPOINT ["java", "-jar", "/app/fluia.jar"]
