package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class KubeWorkloadContracts {
    private KubeWorkloadContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1075,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers: [{name: app, image: 'app:1'}]
                          initContainers: [{name: app, image: 'init:1'}]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers: [{name: app, image: 'app:1'}]
                          initContainers: [{name: init, image: 'init:1'}]
                        """),
                file(1076,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers: [{name: app, image: 'app:1'}]
                          volumes: [{name: tmp, emptyDir: {}}, {name: tmp, emptyDir: {}}]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers: [{name: app, image: 'app:1'}]
                          volumes: [{name: data, emptyDir: {}}, {name: tmp, emptyDir: {}}]
                        """),
                file(1077,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: tmp, mountPath: /data}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: data, mountPath: /data}
                        """),
                file(1078,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: data, mountPath: /data}
                                - {name: data, mountPath: /data}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: data, mountPath: /files}
                                - {name: data, mountPath: /data}
                        """),
                file(1079,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: data, mountPath: /data, subPath: '../cache'}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          volumes: [{name: data, emptyDir: {}}]
                          containers:
                            - name: app
                              image: app:1
                              volumeMounts:
                                - {name: data, mountPath: /data, subPath: 'cache'}
                        """),
                file(1080,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers:
                            - name: app
                              image: app:1
                              ports: [{name: http, containerPort: '8080'}]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          containers:
                            - name: app
                              image: app:1
                              ports: [{name: http, containerPort: 8080}]
                        """),
                file(1081,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          hostNetwork: true
                          containers:
                            - name: app
                              image: app:1
                              ports: [{containerPort: 8080, hostPort: 9090}]
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          hostNetwork: true
                          containers:
                            - name: app
                              image: app:1
                              ports: [{containerPort: 8080, hostPort: 8080}]
                        """),
                file(1082,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          resources: {requests: {cpu: 200m}}
                          containers:
                            - name: app
                              image: app:1
                              resources: {requests: {cpu: 250m}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          resources: {requests: {cpu: 300m}}
                          containers:
                            - name: app
                              image: app:1
                              resources: {requests: {cpu: 250m}}
                        """),
                file(1083,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          resources: {limits: {memory: 1Gi}}
                          containers:
                            - name: app
                              image: app:1
                              resources: {requests: {memory: 64Mi}, limits: {memory: 2Gi}}
                        """,
                        """
                        apiVersion: v1
                        kind: Pod
                        metadata: {name: shop}
                        spec:
                          resources: {limits: {memory: 1Gi}}
                          containers:
                            - name: app
                              image: app:1
                              resources: {requests: {memory: 64Mi}, limits: {memory: 512Mi}}
                        """),
                file(1084,
                        "deploy/shop.yaml",
                        """
                        apiVersion: batch/v1
                        kind: Job
                        metadata: {name: shop}
                        spec:
                          template: {spec: {restartPolicy: Always, containers: [{name: app, image: 'app:1'}]}}
                        """,
                        """
                        apiVersion: batch/v1
                        kind: Job
                        metadata: {name: shop}
                        spec:
                          template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """),
                file(1085,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: invalid}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1086,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchExpressions: [{key: app, operator: Exists, values: [shop]}]}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchExpressions: [{key: app, operator: Exists}]}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1087,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          minReadySeconds: 100
                          progressDeadlineSeconds: 100
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          minReadySeconds: 100
                          progressDeadlineSeconds: 101
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1088,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          strategy: {type: Recreate, rollingUpdate: {maxSurge: 1}}
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          strategy: {type: RollingUpdate, rollingUpdate: {maxSurge: 1}}
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1089,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          strategy: {rollingUpdate: {maxUnavailable: 0, maxSurge: '0%'}}
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          strategy: {rollingUpdate: {maxUnavailable: 0, maxSurge: '25%'}}
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1090,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          replicas: -1
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          replicas: 1
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        """),
                file(1091,
                        "deploy/shop.yaml",
                        """
                        apiVersion: policy/v1
                        kind: PodDisruptionBudget
                        metadata: {name: shop}
                        spec:
                          minAvailable: 1
                          maxUnavailable: 1
                          selector: {matchLabels: {app: shop}}
                        """,
                        """
                        apiVersion: policy/v1
                        kind: PodDisruptionBudget
                        metadata: {name: shop}
                        spec:
                          minAvailable: 1
                          selector: {matchLabels: {app: shop}}
                        """),
                file(1092,
                        "deploy/shop.yaml",
                        """
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 6
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 75}}
                        """,
                        """
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 1
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 75}}
                        """),
                file(1093,
                        "deploy/shop.yaml",
                        """
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 2
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 0}}
                        """,
                        """
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 2
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 75}}
                        """),
                file(1094,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  resources: {requests: {memory: 64Mi}}
                        ---
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 2
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 75}}
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  resources: {requests: {cpu: 50m, memory: 64Mi}}
                        ---
                        apiVersion: autoscaling/v2
                        kind: HorizontalPodAutoscaler
                        metadata: {name: shop}
                        spec:
                          scaleTargetRef: {apiVersion: apps/v1, kind: Deployment, name: shop}
                          minReplicas: 2
                          maxReplicas: 5
                          metrics:
                            - type: Resource
                              resource: {name: cpu, target: {type: Utilization, averageUtilization: 75}}
                        """),
                file(1095,
                        "deploy/shop.yaml",
                        """
                        apiVersion: v1
                        kind: Service
                        metadata: {name: shop}
                        spec:
                          selector: {app: shop}
                          ports: [{port: 80, targetPort: '8080'}]
                        """,
                        """
                        apiVersion: v1
                        kind: Service
                        metadata: {name: shop}
                        spec:
                          selector: {app: shop}
                          ports: [{port: 80, targetPort: 8080}]
                        """),
                file(1096,
                        "deploy/shop.yaml",
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        ---
                        apiVersion: v1
                        kind: Service
                        metadata: {name: shop}
                        spec:
                          selector: {app: shop}
                          ports: [{port: 80, targetPort: https}]
                        """,
                        """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata: {name: shop}
                        spec:
                          selector: {matchLabels: {app: shop}}
                          template:
                            metadata: {labels: {app: shop}}
                            spec:
                              containers:
                                - name: app
                                  image: app:1
                                  ports: [{containerPort: 8080, name: http}]
                        ---
                        apiVersion: v1
                        kind: Service
                        metadata: {name: shop}
                        spec:
                          selector: {app: shop}
                          ports: [{port: 80, targetPort: http}]
                        """),
                file(1097,
                        "deploy/shop.yaml",
                        """
                        apiVersion: batch/v1
                        kind: Job
                        metadata: {name: shop}
                        spec:
                          parallelism: 2
                          completionMode: Indexed
                          template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """,
                        """
                        apiVersion: batch/v1
                        kind: Job
                        metadata: {name: shop}
                        spec:
                          parallelism: 2
                          completions: 4
                          completionMode: Indexed
                          template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """),
                file(1098,
                        "deploy/shop.yaml",
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 0 1 * * *'
                          concurrencyPolicy: Forbid
                          timeZone: UTC
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """,
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 1 * * *'
                          concurrencyPolicy: Forbid
                          timeZone: UTC
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """),
                file(1099,
                        "deploy/shop.yaml",
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 1 * * *'
                          concurrencyPolicy: Forbid
                          timeZone: Local
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """,
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 1 * * *'
                          concurrencyPolicy: Forbid
                          timeZone: UTC
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """),
                file(1100,
                        "deploy/shop.yaml",
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 1 * * *'
                          concurrencyPolicy: Ignore
                          timeZone: UTC
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """,
                        """
                        apiVersion: batch/v1
                        kind: CronJob
                        metadata: {name: shop}
                        spec:
                          schedule: '0 1 * * *'
                          concurrencyPolicy: Forbid
                          timeZone: UTC
                          jobTemplate:
                            spec:
                              template: {spec: {restartPolicy: Never, containers: [{name: app, image: 'app:1'}]}}
                        """));
    }
}
