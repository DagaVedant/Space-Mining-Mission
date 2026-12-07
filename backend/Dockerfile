FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
RUN groupadd --system app && useradd --system --gid app app
WORKDIR /app
COPY --from=build /build/target/backend.jar backend.jar
USER app

# Sized for a 512 MB instance: about 280 MB of heap, the rest for metaspace, code cache,
# thread stacks and the 19 MiB each concurrent password hash needs (at most two at a time).
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=55 -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=64m -Xss512k -XX:+ExitOnOutOfMemoryError"
ENV PORT=3001
EXPOSE 3001
ENTRYPOINT ["java", "-jar", "backend.jar"]
