package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class JavaPlatformContracts {
    private JavaPlatformContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1101,
                        "build.gradle",
                        """
                        java { toolchain { languageVersion = JavaLanguageVersion.of(11) } }
                        tasks.withType(JavaCompile).configureEach { options.release = 21 }
                        """,
                        """
                        java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
                        tasks.withType(JavaCompile).configureEach { options.release = 21 }
                        """),
                file(1102,
                        "build.gradle",
                        "java { sourceCompatibility = '17'; targetCompatibility = '11' }",
                        "java { sourceCompatibility = '17'; targetCompatibility = '17' }"),
                file(1103,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21-jdk
                        RUN jaotc --output core.so --module java.base
                        """,
                        """
                        FROM eclipse-temurin:11-jdk
                        RUN jaotc --output core.so --module java.base
                        """),
                file(1104,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java","-XX:+UseAOT","-jar","app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java","-jar","app.jar"]
                        """),
                file(1105,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:11
                        ENTRYPOINT ["java","-XX:+UseAOT","-jar","app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:11
                        ENTRYPOINT ["java","-XX:+UnlockExperimentalVMOptions","-XX:+UseAOT","-jar","app.jar"]
                        """),
                file(1106,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java","-XX:+UseParallelGC","-XX:+UseSerialGC","-jar","app.jar"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENTRYPOINT ["java","-XX:+UseParallelGC","-XX:-UseParallelGC","-XX:+UseSerialGC","-jar","app.jar"]
                        """),
                RuleExample.pair(1288,
                        "import java.util.Map; class Modes { Object table = Map.of(1, 10, 2 - 1, 20); }",
                        "import java.util.Map; class Modes { Object table = Map.of(1, 10, 1L, 20); }"));
    }
}
