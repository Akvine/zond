package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class HttpResponses {
    private HttpResponses() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(873, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @DeleteMapping("/orders/{id}")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(HttpStatus.NO_CONTENT).body("deleted");
                            }
                        }
                        """,
                        ".body(\"deleted\")", ".build()"),
                change(874, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(701).build();
                            }
                        }
                        """,
                        "701", "503"),
                change(875, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders/{id}")
                            public ResponseEntity<?> order() {
                                ProblemDetail problem = ProblemDetail.forStatus(404);
                                return ResponseEntity.status(200).body(problem);
                            }
                        }
                        """,
                        "status(200)", "status(404)"),
                change(876, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(405).build();
                            }
                        }
                        """,
                        ".build()", ".allow(HttpMethod.GET, HttpMethod.POST).build()"),
                change(877, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
                            }
                        }
                        """,
                        ".build()", ".header(HttpHeaders.WWW_AUTHENTICATE, \"Bearer\").build()"),
                change(878, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @DeleteMapping("/orders/{id}")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(204).contentLength(0).build();
                            }
                        }
                        """,
                        ".contentLength(0)", ""),
                change(879, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @ExceptionHandler(IllegalArgumentException.class)
                            public ResponseEntity<?> order() {
                                return ResponseEntity.ok("invalid");
                            }
                        }
                        """,
                        "ok(\"invalid\")", "badRequest().body(\"invalid\")"),
                change(880, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(400).build();
                            }
                        }
                        """,
                        "400", "415"),
                change(881, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(500).build();
                            }
                        }
                        """,
                        "500", "400"),
                change(882, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "2s").build();
                            }
                        }
                        """,
                        "\"2s\"", "\"2\""),
                change(883, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders") @ResponseStatus(code = HttpStatus.GONE, reason = "gone")
                            public String order() {
                                return "retired";
                            }
                        }
                        """,
                        ", reason = \"gone\"", ""),
                change(884, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders") @ResponseStatus(HttpStatus.ACCEPTED)
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(HttpStatus.OK).build();
                            }
                        }
                        """,
                        "HttpStatus.OK", "HttpStatus.ACCEPTED"),
                change(885, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @PostMapping("/orders")
                            public ResponseEntity<?> order() {
                                return ResponseEntity.status(201).body("123");
                            }
                        }
                        """,
                        "status(201)", "created(java.net.URI.create(\"/orders/123\"))"),
                change(886, """
                        import org.springframework.http.*;
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.*;
                        @RestController
                        class Endpoint {
                            @GetMapping("/orders")
                            public ResponseEntity<?> order() {
                                byte[] bytes = "Я".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                return ResponseEntity.ok().contentLength(1).body(bytes);
                            }
                        }
                        """,
                        "contentLength(1)", "contentLength(bytes.length)"),
                change(887, """
                        import org.springframework.web.bind.annotation.*;
                        @RestController
                        class PublicReport {
                            @GetMapping("/report")
                            @CrossOrigin(origins = "*", allowCredentials = "true")
                            public String report() {
                                return "ok";
                            }
                        }
                        """,
                        "origins = \"*\"", "origins = \"https://portal.example.org\""));
    }
}
