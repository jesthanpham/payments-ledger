# Stage 1: build the jar (tests run in CI, which has Docker for Testcontainers)
FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q -DskipTests package && mv target/payments-ledger-*.jar app.jar

# Stage 2: a small runtime image with only a JRE and the jar
FROM eclipse-temurin:25-jre
RUN useradd --system --no-create-home ledger
USER ledger
WORKDIR /app
COPY --from=build /build/app.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
