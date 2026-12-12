# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
# Pick up OS security fixes the base image has not rebuilt yet (the Trivy gate failed on a HIGH glibc CVE with a fix available).
RUN apt-get update \
    && apt-get -y --no-install-recommends upgrade \
    && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10001 --no-create-home waitlist
WORKDIR /app
COPY --from=build /build/target/course-waitlist.jar app.jar
ENV PORT=8080 BIND_ADDRESS=0.0.0.0
EXPOSE 8080
USER 10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
