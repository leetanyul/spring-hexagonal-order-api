FROM eclipse-temurin:25.0.5.1_2-jdk-noble@sha256:4b8048a40721206a8880e8cd3a6a699fb3d94be4afb5c8ff587bbd8b303149a1 AS build
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY config config
COPY src/main src/main
RUN sh gradlew --no-daemon bootJar

FROM eclipse-temurin:25.0.5.1_2-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
WORKDIR /app
COPY --from=build /build/build/libs/orders.jar /app/orders.jar
USER 10001:10001
EXPOSE 18081
ENTRYPOINT ["java","-XX:MaxRAMPercentage=70","-jar","/app/orders.jar"]
