package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class DeploymentAndSettings {
    private DeploymentAndSettings() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(290,
                        "src/main/resources/db/migration/V2__order.sql",
                        "DROP TABLE orders;", "ALTER TABLE orders RENAME TO order_history;"),
                file(291,
                        "src/main/resources/db/migration/V2__order.sql",
                        "ALTER TABLE orders ADD COLUMN state VARCHAR(20) NOT NULL;",
                        "ALTER TABLE orders ADD COLUMN state VARCHAR(20) DEFAULT 'OPEN' NOT NULL;"),
                file(292,
                        "src/main/resources/db/migration/V2__order.sql",
                        "ALTER TABLE orders ADD CONSTRAINT fk_user FOREIGN KEY (user_id) REFERENCES users(id);",
                        """
                        ALTER TABLE orders ADD CONSTRAINT fk_user FOREIGN KEY (user_id) REFERENCES users(id);
                        CREATE INDEX ix_user ON orders(user_id);
                        """),
                file(293,
                        "src/main/resources/db/migration/V2__order.sql",
                        "UPDATE orders SET status='EXPIRED';",
                        "UPDATE orders SET status='EXPIRED' WHERE due_date < CURRENT_DATE;"),
                file(294,
                        "build.gradle",
                        """
                        dependencies {
                            implementation 'org.example:billing:1.+'
                        }
                        """,
                        """
                        dependencies {
                            implementation 'org.example:billing:1.4'
                        }
                        """),
                file(295,
                        "build.gradle",
                        """
                        dependencies {
                            implementation 'org.example:billing:1.0'
                            implementation 'org.example:billing:1.0'
                        }
                        """,
                        """
                        dependencies {
                            implementation 'org.example:billing:1.0'
                        }
                        """),
                file(296,
                        "build.gradle",
                        """
                        dependencies {
                            implementation 'org.junit.jupiter:junit-jupiter:5.11.0'
                        }
                        """,
                        """
                        dependencies {
                            testImplementation 'org.junit.jupiter:junit-jupiter:5.11.0'
                        }
                        """),
                file(297,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        USER root
                        CMD ["java","-version"]
                        """,
                        """
                        FROM eclipse-temurin:21
                        USER 10001
                        CMD ["java","-version"]
                        """),
                file(298, "Dockerfile", "FROM eclipse-temurin:latest", "FROM eclipse-temurin:21.0.4_7-jre"),
                file(299,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ADD app.jar /app.jar
                        """,
                        """
                        FROM eclipse-temurin:21
                        COPY app.jar /app.jar
                        """),
                file(300,
                        "Dockerfile",
                        """
                        FROM eclipse-temurin:21
                        ENV DATABASE_PASSWORD=exampleOnly234
                        """,
                        """
                        FROM eclipse-temurin:21
                        ENV DATABASE_NAME=orders
                        """),
                new RuleExample(301,
                        Map.of("src/main/java/shop/Shop.java", "@Service class Shop { @Value(\"${shop.host}\") String host; }", "src/main/resources/application.properties", "shop.port=8080"),
                        Map.of("src/main/java/shop/Shop.java", "@Service class Shop { @Value(\"${shop.host}\") String host; }", "src/main/resources/application.properties", "shop.host=localhost")),
                new RuleExample(302,
                        Map.of("src/main/java/shop/Shop.java", "@Service class Shop { @Value(\"${shop.host}\") String host; }", "src/main/resources/application.properties", """
                        shop.host=localhost
                        shop.legacy=old
                        """),
                        Map.of("src/main/java/shop/Shop.java", "@Service class Shop { @Value(\"${shop.host}\") String host; }", "src/main/resources/application.properties", "shop.host=localhost")),
                new RuleExample(303,
                        Map.of("src/main/resources/messages.properties", "name=Name", "src/main/resources/messages_de.properties", """
                        name=Name
                        city=Stadt
                        """),
                        Map.of("src/main/resources/messages.properties", "name=Name", "src/main/resources/messages_de.properties", "name=Name")),
                file(304,
                        "src/main/resources/application.properties",
                        """
                        shop.mode=A
                        shop.mode=B
                        """,
                        "shop.mode=B"),
                new RuleExample(305,
                        Map.of("src/main/resources/application-east.properties", """
                        shop.city=Sochi
                        shop.limit=5
                        """, "src/main/resources/application-west.properties", "shop.city=Tula"),
                        Map.of("src/main/resources/application-east.properties", """
                        shop.city=Sochi
                        shop.limit=5
                        """, "src/main/resources/application-west.properties", """
                        shop.city=Tula
                        shop.limit=6
                        """)),
                new RuleExample(306,
                        Map.of("src/main/resources/application.properties", "shop.limit=5", "src/main/resources/application.yml", """
                        shop:
                          limit: 6
                        """),
                        Map.of("src/main/resources/application.properties", "shop.limit=5", "src/main/resources/application.yml", """
                        shop:
                          limit: 5
                        """)),
                file(307,
                        "src/main/resources/logback.xml",
                        """
                        <configuration>
                        <root level="DEBUG"/>
                        </configuration>
                        """,
                        """
                        <configuration>
                        <root level="INFO"/>
                        </configuration>
                        """),
                file(308,
                        "src/main/resources/logback.xml",
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.FileAppender"><file>orders.log</file></appender>
                        <root level="INFO"><appender-ref ref="APP"/></root>
                        </configuration>
                        """,
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.ConsoleAppender"/>
                        <root level="INFO"><appender-ref ref="APP"/></root>
                        </configuration>
                        """),
                file(309,
                        "src/main/resources/logback.xml",
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.ConsoleAppender"/>
                        <root level="INFO"/>
                        </configuration>
                        """,
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.ConsoleAppender"/>
                        <root level="INFO"><appender-ref ref="APP"/></root>
                        </configuration>
                        """),
                file(310,
                        "src/main/resources/logback.xml",
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.ConsoleAppender"><encoder><pattern>%class %line %msg%n</pattern></encoder></appender>
                        </configuration>
                        """,
                        """
                        <configuration>
                        <appender name="APP" class="ch.qos.logback.core.ConsoleAppender"><encoder><pattern>%logger %msg%n</pattern></encoder></appender>
                        </configuration>
                        """),
                file(311,
                        "docker-compose.yml",
                        """
                        services:
                          orders:
                            image: postgres:latest
                        """,
                        """
                        services:
                          orders:
                            image: postgres:16.5
                        """),
                file(312,
                        "docker-compose.yml",
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            environment:
                              POSTGRES_PASSWORD: OnlyExample42
                        """,
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            environment:
                              POSTGRES_PASSWORD: ${DB_PASSWORD}
                        """),
                file(313,
                        "docker-compose.yml",
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            privileged: true
                        """,
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            privileged: false
                        """),
                file(314,
                        "docker-compose.yml",
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            ports:
                              - "5432:5432"
                        """,
                        """
                        services:
                          orders:
                            image: postgres:16.5
                            ports:
                              - "127.0.0.1:5432:5432"
                        """),
                file(315,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  resources:
                                    requests:
                                      cpu: 100m
                                      memory: 256Mi
                                    limits:
                                      cpu: 1
                                      memory: 512Mi
                        """),
                file(316,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  readinessProbe:
                                    tcpSocket:
                                      port: 8080
                                  livenessProbe:
                                    tcpSocket:
                                      port: 8080
                        """),
                file(317,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:latest
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                        """),
                file(318,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  securityContext:
                                    privileged: true
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  securityContext:
                                    privileged: false
                        """),
                file(319,
                        "k8s/deployment.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  env:
                                    - name: DB_PASSWORD
                                      value: OnlyExample42
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: orders
                        spec:
                          template:
                            spec:
                              containers:
                                - name: orders
                                  image: shop/orders:2.1
                                  env:
                                    - name: DB_PASSWORD
                                      valueFrom:
                                        secretKeyRef:
                                          name: app-creds
                                          key: password
                        """),
                file(320,
                        ".github/workflows/build.yml",
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - run: ./gradlew test
                                env:
                                  DB_PASSWORD: OnlyExample42
                        """,
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - run: ./gradlew test
                                env:
                                  DB_PASSWORD: ${{ secrets.DB_PASSWORD }}
                        """),
                file(321,
                        ".github/workflows/build.yml",
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - uses: actions/checkout@main
                        """,
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - uses: actions/checkout@v4
                        """),
                file(322,
                        ".github/workflows/build.yml",
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - run: mvn package -DskipTests
                        """,
                        """
                        name: build
                        on: push
                        jobs:
                          check:
                            runs-on: ubuntu-latest
                            steps:
                              - run: mvn verify
                        """));
    }
}
