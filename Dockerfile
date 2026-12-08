# apifoundry: multi-stage build. Build with: docker compose up -d --build

# 1. Build: Maven + JDK 25, sources only (pom.xml and src/)
FROM maven:3-eclipse-temurin-25-noble AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -q -B package

# 2. Trim: a runtime with only the modules the jar needs (expected: java.base,jdk.httpserver)
RUN jdeps --print-module-deps --ignore-missing-deps target/apifoundry.jar > /build/modules.txt \
 && jlink --add-modules "$(cat /build/modules.txt)" --strip-debug --no-header-files --no-man-pages \
          --compress=zip-6 --output /jre

# 3. Runtime: same OS family as the build image, non-root, /jre and the jar only
FROM ubuntu:24.04
RUN groupadd --system app && useradd --system --gid app --no-create-home --shell /usr/sbin/nologin app
COPY --from=build /jre /opt/jre
COPY --from=build /build/target/apifoundry.jar /app/apifoundry.jar
ENV PATH="/opt/jre/bin:${PATH}"
USER app
EXPOSE 8080 9090
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Dsun.net.httpserver.maxReqTime=30", "-Dsun.net.httpserver.maxRspTime=60", "-jar", "/app/apifoundry.jar"]
