package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class ComposeContracts {
    private ComposeContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1052,
                        "compose.yaml",
                        """
                        services:
                          app:
                            command: [java, -version]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                        """),
                file(1053,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            build: {dockerfile: Dockerfile, dockerfile_inline: 'FROM alpine:3.20'}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            build: {dockerfile_inline: 'FROM alpine:3.20'}
                        """),
                file(1054,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            platform: linux/arm64
                            build: {platforms: [linux/amd64]}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            platform: linux/arm64
                            build: {platforms: [linux/amd64, linux/arm64]}
                        """),
                file(1055,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            build: {additional_contexts: {data: 'service:db'}}
                          db:
                            image: db:1
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            build: {additional_contexts: {data: './local'}}
                          db:
                            image: db:1
                        """),
                file(1056,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            network_mode: host
                            networks: [default]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            network_mode: host
                        """),
                file(1057,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            networks: [external]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            networks: [default]
                        """),
                file(1058,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            volumes: ['data:/data']
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            volumes: ['./data:/data']
                        """),
                file(1059,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            configs: [absent]
                        configs:
                          settings: {external: true}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            configs: [settings]
                        configs:
                          settings: {external: true}
                        """),
                file(1060,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: [cache]
                          db:
                            image: db:1
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: [db]
                          db:
                            image: db:1
                        """),
                file(1061,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: [db]
                          db:
                            image: db:1
                            depends_on: [app]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            working_dir: /srv
                          db:
                            image: db:1
                            depends_on: [app]
                        """),
                file(1062,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: {db: {condition: ready}}
                          db:
                            image: db:1
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: {db: {condition: service_started}}
                          db:
                            image: db:1
                        """),
                file(1063,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: {db: {condition: service_healthy}}
                          db:
                            image: db:1
                            healthcheck: {disable: true}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: {db: {condition: service_started}}
                          db:
                            image: db:1
                            healthcheck: {disable: true}
                        """),
                file(1064,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            healthcheck: {test: [curl, localhost]}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            healthcheck: {test: [CMD, curl, localhost]}
                        """),
                file(1065,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            scale: 2
                            deploy: {replicas: 3}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            scale: 3
                            deploy: {replicas: 3}
                        """),
                file(1066,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            container_name: app
                            scale: 2
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            container_name: app
                            scale: 1
                        """),
                file(1067,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 1g
                            deploy: {resources: {limits: {memory: 512m}}}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 1g
                            deploy: {resources: {limits: {memory: 1024m}}}
                        """),
                file(1068,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 512Mi
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 512MiB
                        """),
                file(1069,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 256m
                            entrypoint: [java, -Xmx512m, -jar, app.jar]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 1g
                            entrypoint: [java, -Xmx512m, -jar, app.jar]
                        """),
                file(1070,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            environment: {JAVA_TOOL_OPTIONS: '-Xms1g -Xmx512m'}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            environment: {JAVA_TOOL_OPTIONS: '-Xms128m -Xmx512m'}
                        """),
                file(1071,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            environment: {JAVA_OPTS: -Xmx128m}
                            command: [sh, -c, 'exec java $JAVA_OPTS -jar app.jar']
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            environment: {JAVA_OPTS: -Xmx128m}
                            command: [sh, -c, 'exec java $$JAVA_OPTS -jar app.jar']
                        """),
                file(1072,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            develop: {watch: [{action: sync, path: './src'}]}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            develop: {watch: [{action: sync, path: './src', target: /src}]}
                        """),
                file(1073,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 1g
                            environment: {JDK_JAVA_OPTIONS: -Xmx1024m}
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            mem_limit: 1g
                            environment: {JDK_JAVA_OPTIONS: -Xmx512m}
                        """),
                file(1074,
                        "compose.yaml",
                        """
                        services:
                          app:
                            image: shop:1
                            depends_on: [db]
                          db:
                            image: db:1
                            profiles: [batch]
                        """,
                        """
                        services:
                          app:
                            image: shop:1
                            profiles: [batch]
                            depends_on: [db]
                          db:
                            image: db:1
                            profiles: [batch]
                        """));
    }
}
