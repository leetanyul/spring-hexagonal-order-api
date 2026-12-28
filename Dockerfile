FROM maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82 AS build
WORKDIR /build
COPY pom.xml .
COPY config config
COPY src/main src/main
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:17-jre-alpine@sha256:2b4113ae80e31f103b284dd3bc3e008add670cf8555417b5b289fa1128f2f0a3
WORKDIR /app
COPY --from=build /build/target/orders.jar /app/orders.jar
USER 10001:10001
EXPOSE 18081
ENTRYPOINT ["java","-XX:MaxRAMPercentage=70","-jar","/app/orders.jar"]
