package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.ScheduledJobOverlapRule;
import ru.akvine.zond.rules.datetime.DatabaseTimezoneMismatchRule;
import ru.akvine.zond.rules.logical.MigrationEntityLengthMismatchRule;
import ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule;
import ru.akvine.zond.rules.performance.KafkaConcurrencyExceedsPartitionsRule;
import ru.akvine.zond.rules.resources.DatabaseConnectionBudgetExceededRule;
import ru.akvine.zond.rules.resources.HttpTimeoutChainMismatchRule;
import ru.akvine.zond.rules.resources.JvmHeapExceedsContainerMemoryRule;
import ru.akvine.zond.rules.resources.RetryBudgetExceededRule;
import ru.akvine.zond.rules.resources.ShutdownTimeoutMismatchRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseDeploymentRulesTest {
    @Test
    public void databaseConnectionBudgetExceeded() {
        verify(new DatabaseConnectionBudgetExceededRule(), """
                @@application.properties
                spring.datasource.hikari.maximum-pool-size=20
                database.max-connections=60
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 4
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx1g
                """, """
                @@application.properties
                spring.datasource.hikari.maximum-pool-size=20
                database.max-connections=60
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 2
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx1g
                """);
    }

    @Test
    public void jvmHeapExceedsContainerMemory() {
        verify(new JvmHeapExceedsContainerMemoryRule(), """
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 4
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx1g
                """, """
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 4
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx256m
                """);
    }

    @Test
    public void shutdownTimeoutMismatch() {
        verify(new ShutdownTimeoutMismatchRule(), """
                @@application.properties
                spring.lifecycle.timeout-per-shutdown-phase=60s
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 4
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx1g
                """, """
                @@application.properties
                spring.lifecycle.timeout-per-shutdown-phase=15s
                @@deploy.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                spec:
                  replicas: 4
                  template:
                    spec:
                      terminationGracePeriodSeconds: 30
                      containers:
                        - name: orders
                          resources:
                            limits:
                              memory: 512Mi
                          env:
                            - name: JAVA_TOOL_OPTIONS
                              value: -Xmx1g
                """);
    }

    @Test
    public void httpTimeoutChainMismatch() {
        verify(new HttpTimeoutChainMismatchRule(), """
                @@application.properties
                spring.mvc.async.request-timeout=3s
                spring.cloud.openfeign.client.config.catalog.readTimeout=5000
                """, """
                @@application.properties
                spring.mvc.async.request-timeout=3s
                spring.cloud.openfeign.client.config.catalog.readTimeout=2000
                """);
    }

    @Test
    public void retryBudgetExceeded() {
        verify(new RetryBudgetExceededRule(), """
                @@application.properties
                resilience4j.retry.retry-aspect-order=20
                resilience4j.timelimiter.time-limiter-aspect-order=10
                resilience4j.retry.instances.orders.max-attempts=3
                resilience4j.retry.instances.orders.wait-duration=2s
                resilience4j.timelimiter.instances.orders.timeout-duration=3s
                """, """
                @@application.properties
                resilience4j.retry.retry-aspect-order=20
                resilience4j.timelimiter.time-limiter-aspect-order=10
                resilience4j.retry.instances.orders.max-attempts=3
                resilience4j.retry.instances.orders.wait-duration=2s
                resilience4j.timelimiter.instances.orders.timeout-duration=5s
                """);
    }

    @Test
    public void scheduledJobOverlap() {
        verify(new ScheduledJobOverlapRule(), """
                class S { @Async @Scheduled(fixedRate=1000) public void run(){ Thread.sleep(2000); } }
                """, """
                class S { @Scheduled(fixedRate=1000) public void run(){ Thread.sleep(2000); } }
                """);
    }

    @Test
    public void kafkaConcurrencyExceedsPartitions() {
        verify(new KafkaConcurrencyExceedsPartitionsRule(), """
                class S { NewTopic topic(){return TopicBuilder.name("orders").partitions(3).build();} @KafkaListener(topics="orders",concurrency="4") void read(Order order){} }
                """, """
                class S { NewTopic topic(){return TopicBuilder.name("orders").partitions(3).build();} @KafkaListener(topics="orders",concurrency="3") void read(Order order){} }
                """);
    }

    @Test
    public void migrationEntityLengthMismatch() {
        verify(new MigrationEntityLengthMismatchRule(), """
                @Entity class Book { @Id Long id; String title; }
                class Input { @Size(max=80) String title; }
                class S { void run(Book b, Input input){ b.setTitle(input.getTitle()); } }
                @@V1.sql
                create table book (id bigint primary key, title varchar(40));
                """, """
                @Entity class Book { @Id Long id; String title; }
                class Input { @Size(max=40) String title; }
                class S { void run(Book b, Input input){ b.setTitle(input.getTitle()); } }
                @@V1.sql
                create table book (id bigint primary key, title varchar(40));
                """);
    }

    @Test
    public void databaseTimezoneMismatch() {
        verify(new DatabaseTimezoneMismatchRule(), """
                @@application.properties
                spring.jpa.properties.hibernate.jdbc.time_zone=UTC
                spring.datasource.url=jdbc:mysql://db/app?serverTimezone=Europe/Moscow
                """, """
                @@application.properties
                spring.jpa.properties.hibernate.jdbc.time_zone=UTC
                spring.datasource.url=jdbc:mysql://db/app?serverTimezone=UTC
                """);
    }

    @Test
    public void profileSpecificBeanMissing() {
        verify(new ProfileSpecificBeanMissingRule(), """
                interface Gateway {}
                @Profile("dev") @Service class LocalGateway implements Gateway {}
                @Service class Checkout { Checkout(Gateway gateway){} }
                @@application.properties
                spring.profiles.active=prod
                """, """
                interface Gateway {}
                @Profile("dev") @Service class LocalGateway implements Gateway {}
                @Service class Checkout { Checkout(Gateway gateway){} }
                @@application.properties
                spring.profiles.active=dev
                """);
    }
}
