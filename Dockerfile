FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src src
RUN mvn -B -q package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/partserp-0.1.0.jar app.jar
USER 65532
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
