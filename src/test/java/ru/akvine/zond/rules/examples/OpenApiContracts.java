package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class OpenApiContracts {
    private OpenApiContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(964,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(965,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                          /orders/{number}:
                            get:
                              parameters: [{name: number, in: path, required: true, schema: {type: string}}]
                              responses:
                                "204": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(966,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                            delete:
                              operationId: findOrder
                              responses:
                                "204": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(967,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                              - {name: id, in: path, required: true, schema: {type: integer}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(968,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: query, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(969,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(970,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: false, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(971,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {$ref: "#/components/schemas/Unknown"}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(972,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(973,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "600": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(974,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(975,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {headers: {}}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(976,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, example: a, examples: {first: {value: b}}, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(977,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: read
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(978,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: body, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                file(979,
                        "interfaces/orders.yaml",
                        """
                        openapi: 3.0.4
                        info: {version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """,
                        """
                        openapi: 3.0.4
                        info: {title: Orders, version: "2"}
                        paths:
                          /orders/{id}:
                            parameters:
                              - {name: id, in: path, required: true, schema: {type: string}}
                            get:
                              operationId: findOrder
                              responses:
                                "200": {description: OK}
                        """),
                new RuleExample(980,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /new:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """)),
                new RuleExample(981,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: true, schema: {type: array, items: {type: string}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """)),
                new RuleExample(982,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: number}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: integer}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: number}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: number}
                        """)),
                new RuleExample(983,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, required: [order], properties: {order: {type: integer}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """)),
                new RuleExample(984,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, required: [order], properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, properties: {order: {type: integer}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, required: [order], properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, required: [order], properties: {order: {type: integer}}}
                        """)),
                new RuleExample(985,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: integer}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: number}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: integer}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: integer}
                        """)),
                new RuleExample(986,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "201":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, properties: {order: {type: integer}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              responses:
                                "200":
                                  description: OK
                                  content:
                                    application/json:
                                      schema: {type: object, properties: {order: {type: integer}}}
                        """)),
                new RuleExample(987,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/xml:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              requestBody:
                                content:
                                  application/json:
                                    schema: {type: object, properties: {order: {type: integer}}}
                        """)),
                new RuleExample(988,
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, explode: false, schema: {type: array, items: {type: string}}}
                        """),
                        Map.of("ancestor/contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """, "contracts/Order.yaml", """
                        openapi: 3.1.1
                        info: {title: Orders, version: "1"}
                        paths:
                          /orders:
                            post:
                              parameters:
                                - {name: tags, in: query, required: false, schema: {type: array, items: {type: string}}}
                        """)));
    }
}
