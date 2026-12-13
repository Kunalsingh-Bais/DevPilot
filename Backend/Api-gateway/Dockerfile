# Stage 1: build the jar with Maven and Java 21.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Copy only the pom first. Docker caches this layer, so dependencies download once, not on every code change.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

# Stage 2: a small runtime image with only Java, no Maven and no source code.
FROM eclipse-temurin:21-jre
WORKDIR /app

# Run as a non-root user. If the app is ever compromised, it has fewer permissions.
RUN useradd --system --no-create-home devPilot
USER devPilot

# Copy the single jar produced by the build stage, and rename it to a fixed name.
COPY --from=build /app/target/*.jar app.jar

# The JVM reads JAVA_TOOL_OPTIONS automatically, so memory limits are set in docker-compose.yml.
ENTRYPOINT ["java", "-jar", "app.jar"]