# Stage 1: Build Spring Boot fat JAR
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build

COPY pom.xml .
RUN mvn -B -q dependency:go-offline || true

COPY src ./src
RUN mvn -B package -DskipTests

# Stage 2: Minimal JRE runtime with non-root user
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

RUN apk add --no-cache tzdata \
    && addgroup -S utfp && adduser -S -G utfp utfp \
    && mkdir -p /app/logs

COPY --from=builder /build/target/utfp-backend-*.jar /app/app.jar

RUN chown -R utfp:utfp /app

ENV TZ=Asia/Shanghai \
    LOG_PATH=/app/logs \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

USER utfp

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD wget -qO- http://127.0.0.1:8080/api/v1/health || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
