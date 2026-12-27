package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class ActuatorContracts {
    private ActuatorContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                new RuleExample(1020,
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        server.port=8080
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/readiness}
                        """),
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        server.port=8080
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/liveness}
                        """)),
                file(1021,
                        "src/main/resources/application.properties",
                        "management.endpoint.health.group.liveness.include=livenessState,db",
                        "management.endpoint.health.group.readiness.include=readinessState,db"),
                new RuleExample(1022,
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.endpoint.health.probes.enabled=false
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/liveness}
                        """),
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.endpoint.health.probes.enabled=true
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/liveness}
                        """)),
                new RuleExample(1023,
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.server.port=9090
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/liveness}
                        """),
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.server.port=9090
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 9090, path: /actuator/health/liveness}
                        """)),
                new RuleExample(1024,
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.endpoints.web.base-path=/monitor
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /actuator/health/liveness}
                        """),
                        Map.of("src/main/resources/application.properties", """
                        spring.application.name=orders
                        management.endpoints.web.base-path=/monitor
                        """, "k8s/deployment.yaml", """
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
                                  livenessProbe:
                                    httpGet: {port: 8080, path: /monitor/health/liveness}
                        """)),
                file(1025,
                        "src/main/resources/application.properties",
                        "management.endpoint.health.group.liveness.additional-path=server:/api/live",
                        "management.endpoint.health.group.liveness.additional-path=server:/live"));
    }
}
