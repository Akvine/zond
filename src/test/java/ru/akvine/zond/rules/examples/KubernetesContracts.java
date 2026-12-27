package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class KubernetesContracts {
    private KubernetesContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1003,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {limits: {memory: 512MiB}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {limits: {memory: 512Mi}}
                        """),
                file(1004,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources:
                                requests: {cpu: 1250m}
                                limits: {cpu: '1'}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources:
                                requests: {cpu: 900m}
                                limits: {cpu: '1'}
                        """),
                file(1005,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {requests: {memory: 400m}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {requests: {memory: 400Mi}}
                        """),
                file(1006,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {requests: {cpu: 0.0005}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {requests: {cpu: 0.005}}
                        """),
                file(1007,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {limits: {cpu: 2}}
                              command: [java, -Xmx1g, -jar, app.jar]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              resources: {limits: {cpu: 2, memory: 2Gi}}
                              command: [java, -Xmx1g, -jar, app.jar]
                        """),
                file(1008,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              command: [java, -Xms2g, -Xmx1g, -jar, app.jar]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              command: [java, -Xms512m, -Xmx1g, -jar, app.jar]
                        """),
                file(1009,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              env:
                                - name: JAVA_TOOL_OPTIONS
                                  value: -XX:MaxRAMPercentage=70 -Xmx512m
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              env:
                                - name: JAVA_TOOL_OPTIONS
                                  value: -XX:MaxRAMPercentage=70
                        """),
                file(1010,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe: {httpGet: {port: 8080}, tcpSocket: {port: 8080}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe: {httpGet: {port: 8080}}
                        """),
                file(1011,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                exec: {command: []}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                exec: {command: [check, -q]}
                        """),
                file(1012,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                grpc: {port: "9090"}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                grpc: {port: 9090}
                        """),
                file(1013,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              ports:
                                - {name: http, containerPort: 8080}
                              readinessProbe:
                                httpGet: {port: health}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              ports:
                                - {name: http, containerPort: 8080}
                              readinessProbe:
                                httpGet: {port: http}
                        """),
                file(1014,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                httpGet: {port: 8080, scheme: https}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                httpGet: {port: 8080, scheme: HTTPS}
                        """),
                file(1015,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                tcpSocket: {port: 8080}
                                periodSeconds: -2
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                tcpSocket: {port: 8080}
                                periodSeconds: 2
                        """),
                file(1016,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              startupProbe:
                                tcpSocket: {port: 8080}
                                successThreshold: 2
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              startupProbe:
                                tcpSocket: {port: 8080}
                                successThreshold: 1
                        """),
                file(1017,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              readinessProbe:
                                httpGet: {port: 8080}
                                terminationGracePeriodSeconds: 30
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              livenessProbe:
                                httpGet: {port: 8080}
                                terminationGracePeriodSeconds: 30
                        """),
                file(1018,
                        "k8s/init.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          initContainers:
                            - name: monitor
                              image: watcher:1.0
                              readinessProbe:
                                tcpSocket: {port: 8040}
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              command: [java, -jar, app.jar]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          initContainers:
                            - name: monitor
                              image: watcher:1.0
                              restartPolicy: Always
                              readinessProbe:
                                tcpSocket: {port: 8040}
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              command: [java, -jar, app.jar]
                        """),
                file(1019,
                        "k8s/orders.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              lifecycle:
                                preStop: {sleep: {seconds: 30}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata:
                          name: orders
                        spec:
                          containers:
                            - name: orders
                              image: shop/orders:2.1
                              lifecycle:
                                preStop: {sleep: {seconds: 5}}
                        """));
    }
}
