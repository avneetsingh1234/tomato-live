FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN mvn -B package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/tomato-1.0.jar app.jar
RUN mkdir /data && chown 10001:10001 /data
USER 10001:10001
ENV DB=/data/tomato.db
EXPOSE 8080
ENTRYPOINT ["java","-jar","app.jar"]
