package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class MicrometerContracts {
    private MicrometerContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(942, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.counter("app.upload", "trace", requestId).increment();
                            }
                        }
                        """,
                        "\"trace\", requestId", "\"phase\", \"accepted\""),
                change(943, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.counter("app.upload." + requestId).increment();
                            }
                        }
                        """,
                        "\"app.upload.\" + requestId", "\"app.upload\""),
                change(944, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.gauge("app.jobs", jobs.size());
                            }
                        }
                        """,
                        "jobs.size()", "jobs, List::size"),
                change(945, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                Gauge.builder("app.progress", new AtomicLong(), AtomicLong::get).register(registry);
                            }
                        }
                        """,
                        ".register(registry)", ".strongReference(true).register(registry)"),
                change(946, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.counter("app.total").increment(-1);
                            }
                        }
                        """,
                        "-1", "1"),
                change(947, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.timer("app.export").record(-9L, TimeUnit.MILLISECONDS);
                            }
                        }
                        """,
                        "-9L", "9L"),
                change(948, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                Tags tags = Tags.of("batch", "jobs");
                                tags.and("phase", "start");
                                registry.counter("app.total", tags);
                            }
                        }
                        """,
                        "tags.and", "tags = tags.and"),
                change(949, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.counter("app.upload", "phase");
                            }
                        }
                        """,
                        "\"phase\"", "\"phase\", \"start\""),
                change(950, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.counter("app.upload");
                                registry.timer("app.upload");
                            }
                        }
                        """,
                        "timer(\"app.upload\")", "timer(\"app.duration\")"),
                change(951, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                Timer.builder("app.export").publishPercentiles(95, 99).register(registry);
                            }
                        }
                        """,
                        "95, 99", "0.95, 0.99"),
                change(952, """
                        import io.micrometer.core.instrument.*;
                        import java.util.concurrent.TimeUnit;
                        import java.util.concurrent.atomic.AtomicLong;
                        import java.util.List;
                        class Batch {
                            public void measure(MeterRegistry registry, String requestId, List<String> jobs) {
                                registry.summary("app.bytes").record(-8.0);
                            }
                        }
                        """,
                        "-8.0", "8.0"),
                pair(953, """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.counter("events", "kind", "online");
                                registry.counter("events", "action", "offline");
                            }
                        }
                        """,
                        """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.counter("events", "kind", "online");
                                registry.counter("events", "kind", "offline");
                            }
                        }
                        """),
                pair(954, """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.counter("events", "kind", "online");
                                registry.config().commonTags("service", "exports");
                            }
                        }
                        """,
                        """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.config().commonTags("service", "exports");
                                registry.counter("events", "kind", "online");
                            }
                        }
                        """),
                pair(955, """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.gauge("hosts", online);
                                registry.gauge("hosts", offline);
                            }
                        }
                        """,
                        """
                        import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
                        import java.util.concurrent.atomic.AtomicInteger;
                        class Exporter {
                            private final AtomicInteger online = new AtomicInteger(1);
                            private final AtomicInteger offline = new AtomicInteger(1);
                            public void wire(PrometheusMeterRegistry registry) {
                                registry.gauge("hosts", online);
                                registry.gauge("offline", offline);
                            }
                        }
                        """));
    }
}
