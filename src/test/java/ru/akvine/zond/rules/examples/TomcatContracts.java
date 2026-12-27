package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class TomcatContracts {
    private TomcatContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                new RuleExample(995,
                        Map.of("build.gradle", "plugins { id \"org.springframework.boot\" version \"3.4.4\" }", "src/main/resources/application.properties", "server.tomcat.max-threads=42"),
                        Map.of("build.gradle", "plugins { id \"org.springframework.boot\" version \"3.4.4\" }", "src/main/resources/application.properties", "server.tomcat.threads.max=42")),
                file(996,
                        "src/main/resources/application.properties",
                        "server.tomcat.accept-count=1GB", "server.tomcat.accept-count=200"),
                file(997,
                        "src/main/resources/application.properties",
                        "server.tomcat.max-connections=-1", "server.tomcat.max-connections=500"),
                file(998,
                        "src/main/resources/application.properties",
                        """
                        server.tomcat.threads.max=12
                        server.tomcat.threads.min-spare=16
                        """,
                        """
                        server.tomcat.threads.max=12
                        server.tomcat.threads.min-spare=4
                        """),
                file(999,
                        "src/main/resources/application.properties",
                        "server.tomcat.max-http-form-post-size=3GB", "server.tomcat.max-http-form-post-size=3MB"),
                file(1000,
                        "src/main/resources/application.properties",
                        "server.tomcat.keep-alive-timeout=30d", "server.tomcat.keep-alive-timeout=20s"),
                file(1001,
                        "src/main/resources/application.properties",
                        "server.tomcat.connection-timeout=700us", "server.tomcat.connection-timeout=700ms"),
                new RuleExample(1002,
                        Map.of("build.gradle", "plugins { id \"org.springframework.boot\" version \"3.4.4\" }", "src/main/resources/application.properties", """
                        spring.threads.virtual.enabled=true
                        server.tomcat.threads.max=80
                        """),
                        Map.of("build.gradle", "plugins { id \"org.springframework.boot\" version \"3.4.4\" }", "src/main/resources/application.properties", """
                        spring.threads.virtual.enabled=true
                        server.tomcat.max-connections=80
                        """)));
    }
}
