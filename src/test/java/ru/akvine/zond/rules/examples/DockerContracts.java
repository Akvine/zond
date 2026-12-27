package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class DockerContracts {
    private DockerContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1043,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENV JAVA_OPTS=-Xmx128m
                        ENTRYPOINT ["java", "$JAVA_OPTS", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENV JAVA_OPTS=-Xmx128m
                        ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
                        """),
                file(1044,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        CMD ["java", "-version"]
                        CMD ["java", "-jar", "app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        CMD ["java", "-version"]
                        FROM eclipse-temurin:21
                        CMD ["java", "-jar", "app.jar"]
                        """),
                file(1045,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT exec java -jar app.jar
                        CMD ["--server.port=9090"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        CMD ["--server.port=9090"]
                        """),
                file(1046,
                        "Dockerfile",
                        """
                        FROM alpine:3.20 AS Build
                        FROM eclipse-temurin:21 AS build
                        """,
                        """
                        FROM alpine:3.20 AS build
                        FROM eclipse-temurin:21 AS app
                        """),
                file(1047,
                        "Dockerfile",
                        """
                        FROM alpine:3.20 AS files
                        COPY --from=runtime /app.jar /app.jar
                        FROM files AS runtime
                        """,
                        """
                        FROM alpine:3.20 AS files
                        FROM eclipse-temurin:21 AS runtime
                        COPY --from=files /app.jar /app.jar
                        """),
                file(1048,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:${JDK}
                        ARG JDK=21
                        """,
                        """
                        ARG JDK=21
                        FROM eclipse-temurin:${JDK}
                        """),
                file(1049,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        COPY . .
                        RUN mvn -B dependency:go-offline
                        """,
                        """
                        FROM eclipse-temurin:21
                        COPY pom.xml .
                        RUN mvn -B dependency:go-offline
                        COPY src ./src
                        """),
                file(1050,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        RUN apt-get update
                        RUN apt-get install -y unzip
                        """,
                        """
                        FROM eclipse-temurin:21
                        RUN apt-get update && apt-get install -y unzip
                        """),
                file(1051,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        COPY assets.zip /work/
                        RUN unzip /work/assets.zip && rm /work/assets.zip
                        """,
                        """
                        FROM eclipse-temurin:21
                        COPY assets.zip /work/
                        RUN unzip /work/assets.zip
                        FROM eclipse-temurin:21
                        COPY --from=0 /work/app /app
                        """));
    }
}
