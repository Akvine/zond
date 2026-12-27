package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.datetime.IncompatibleTimeUnitsRule;
import ru.akvine.zond.rules.logical.DecreasingMicrometerCounterRule;
import ru.akvine.zond.rules.logical.DiscardedMetricTagsRule;
import ru.akvine.zond.rules.logical.EphemeralGaugeStateRule;
import ru.akvine.zond.rules.logical.FrozenGaugeValueRule;
import ru.akvine.zond.rules.logical.LateCommonMetricTagsRule;
import ru.akvine.zond.rules.logical.MetricTypeConflictRule;
import ru.akvine.zond.rules.logical.MissingMetricTagValueRule;
import ru.akvine.zond.rules.logical.NegativeDistributionValueRule;
import ru.akvine.zond.rules.logical.NegativeTimerDurationRule;
import ru.akvine.zond.rules.logical.OutOfRangePercentileRule;
import ru.akvine.zond.rules.logical.PrometheusTagKeyMismatchRule;
import ru.akvine.zond.rules.logical.ReboundGaugeStateRule;
import ru.akvine.zond.rules.performance.HighCardinalityMetricTagRule;
import ru.akvine.zond.rules.performance.UnboundedMetricNameRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class MetricContractsPrecisionTest {
    private static final String HEAD = """
            import io.micrometer.core.instrument.*;
            import io.micrometer.core.instrument.Timer;
            import io.micrometer.core.instrument.config.MeterFilter;
            import java.util.concurrent.TimeUnit;
            import java.util.concurrent.atomic.AtomicLong;
            import java.time.Duration;
            import java.util.List;
            import java.util.UUID;
            class Instruments {
                public void collect(MeterRegistry registry, MeterRegistry other, long orderId,
                                    String userId, Throwable failure, List<String> jobs, boolean valid) {
                    %s
                }
            }
            """;

    private List<Violation> scan(EnterpriseRule rule, String source) {
        return rule.checkContext(sample(HEAD.formatted(source)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"userId", "String.valueOf(orderId)", "UUID.randomUUID().toString()",
            "failure.getMessage()", "\"/orders/\" + orderId", "\"/orders/%d\".formatted(orderId)"})
    public void followsValuesInsteadOfMatchingTheTagName(String value) {
        HighCardinalityMetricTagRule rule = new HighCardinalityMetricTagRule();
        String body = "String label = " + value + "; registry.counter(\"orders\", \"route\", label);";
        assertThat(scan(rule, body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"guest\"", "userId.isBlank() ? \"guest\" : \"known\"", "String.valueOf(orderId % 16)",
            "failure.getClass().getSimpleName()", "\"/orders/{id}\""})
    public void boundedLabelsAndTemplatesRemainQuiet(String label) {
        assertThat(scan(new HighCardinalityMetricTagRule(),
                "Timer.builder(\"orders\").tag(\"userId\", " + label + ").register(registry);")).isEmpty();
    }

    @Test
    public void aFilterMustActuallyApplyBeforeRegistration() {
        HighCardinalityMetricTagRule rule = new HighCardinalityMetricTagRule();
        String install = "registry.config().meterFilter(MeterFilter.maximumAllowableTags("
                + "\"app\", \"user\", 50, MeterFilter.deny()));";
        String register = "registry.counter(\"app.jobs\", \"user\", userId);";
        assertThat(scan(rule, install + register)).isEmpty();
        assertThat(scan(rule, register + install)).hasSize(1);
        assertThat(scan(rule, "if (valid) { " + install + " }" + register)).hasSize(1);
        assertThat(scan(rule, install.replace("registry", "other") + register)).hasSize(1);
        assertThat(scan(rule, install.replace("deny", "accept") + register)).hasSize(1);
        assertThat(scan(rule, install.replace("\"app\"", "\"wrong\"") + register)).hasSize(1);
        assertThat(scan(rule, install.replace("\"user\"", "\"order\"") + register)).hasSize(1);
    }

    @Test
    public void listOfTagsAndFluentTagsAreRecognized() {
        HighCardinalityMetricTagRule rule = new HighCardinalityMetricTagRule();
        String tags = "Tags first = Tags.of(\"region\", \"north\");"
                + "Tags second = first.and(\"customer\", userId); registry.timer(\"t\", second);";
        assertThat(scan(rule, tags)).hasSize(1);
        assertThat(scan(rule, "Counter.builder(\"t\").tags(List.of(Tag.of(\"u\", userId))).register(registry);")).hasSize(1);
        assertThat(scan(rule, "String stable = \"fixed\"; registry.timer(\"t\", Tags.of(\"id\", stable));")).isEmpty();
    }

    @Test
    public void builderKeepsWeakStateUnlessTheCallerOwnsIt() {
        EphemeralGaugeStateRule rule = new EphemeralGaugeStateRule();
        String weak = "Gauge.builder(\"queue\", new AtomicLong(), AtomicLong::get)%s.register(registry);";
        assertThat(scan(rule, weak.formatted(""))).hasSize(1);
        assertThat(scan(rule, weak.formatted(".strongReference(true)"))).isEmpty();
        assertThat(scan(rule, weak.formatted(".strongReference(false)"))).hasSize(1);
        assertThat(scan(rule, "AtomicLong n = new AtomicLong(); registry.gauge(\"n\",n);")).hasSize(1);
        assertThat(scan(rule, "AtomicLong n = new AtomicLong(); registry.gauge(\"n\",n); keep(n);")).isEmpty();
        assertThat(scan(rule, "AtomicLong n = registry.gauge(\"n\", new AtomicLong()); keep(n);")).isEmpty();
        assertThat(scan(rule, "Gauge.builder(\"queue\", () -> jobs.size()).register(registry);")).isEmpty();
    }

    @Test
    public void measuringAValueIsDifferentFromProvidingAGetter() {
        FrozenGaugeValueRule rule = new FrozenGaugeValueRule();
        assertThat(scan(rule, "registry.gauge(\"q\", jobs.size());")).hasSize(1);
        assertThat(scan(rule, "registry.gauge(\"q\", Tags.empty(), jobs.size());")).hasSize(1);
        assertThat(scan(rule, "registry.gauge(\"q\", jobs, List::size);")).isEmpty();
        assertThat(scan(rule, "Gauge.builder(\"q\", jobs, List::size).register(registry);")).isEmpty();
    }

    @Test
    public void meterIdentityIncludesTheRegistryAndAllTagsIndependentOfTheirOrder() {
        MetricTypeConflictRule rule = new MetricTypeConflictRule();
        String counter = "registry.counter(\"work\", \"kind\", \"read\", \"region\", \"us\");";
        String timer = "Timer.builder(\"work\").tag(\"region\", \"us\").tag(\"kind\", \"read\").register(registry);";
        assertThat(scan(rule, counter + timer)).hasSize(1);
        assertThat(scan(rule, timer + counter)).hasSize(1);
        assertThat(scan(rule, counter + timer.replace("registry", "other"))).isEmpty();
        assertThat(scan(rule, counter + timer.replace("read", "write"))).isEmpty();
        assertThat(scan(rule, "if (valid) { " + counter + " } else { " + timer + " }")).isEmpty();
        assertThat(scan(rule, counter + "registry.clear();" + timer)).isEmpty();
    }

    @Test
    public void timeUnitsAreCheckedAtTheMicrometerBoundary() {
        String start = "long before = System.nanoTime(); long elapsed = System.nanoTime() - before;";
        IncompatibleTimeUnitsRule rule = new IncompatibleTimeUnitsRule();
        assertThat(scan(rule, start + "registry.timer(\"job\").record(elapsed, TimeUnit.MILLISECONDS);")).hasSize(1);
        assertThat(scan(rule, start + "registry.timer(\"job\").record(elapsed, TimeUnit.NANOSECONDS);")).isEmpty();
        assertThat(scan(rule, start + "registry.timer(\"job\").record(elapsed / 1_000_000L, TimeUnit.MILLISECONDS);")).isEmpty();
        assertThat(scan(rule, start + "registry.timer(\"job\").record(TimeUnit.NANOSECONDS.toMillis(elapsed),"
                + " TimeUnit.MILLISECONDS);")).isEmpty();
    }

    @Test
    public void invalidMeasurementsAreNarrowedByReceiverAndOperation() {
        assertThat(scan(new DecreasingMicrometerCounterRule(), "registry.counter(\"c\").increment(4 - 9);")).hasSize(1);
        assertThat(scan(new NegativeTimerDurationRule(), "registry.timer(\"t\").record(Duration.ofNanos(-9));")).hasSize(1);
        assertThat(scan(new NegativeDistributionValueRule(), "registry.summary(\"s\").record(-9.5);")).hasSize(1);
        assertThat(scan(new NegativeDistributionValueRule(), "registry.summary(\"s\").record(0);")).isEmpty();
        assertThat(scan(new OutOfRangePercentileRule(), "Timer.builder(\"t\").publishPercentiles(0, 0.99, 1)"
                + ".register(registry);")).isEmpty();
        assertThat(scan(new MissingMetricTagValueRule(), "registry.timer(\"t\", Tags.of(\"a\", \"b\"));")).isEmpty();
        assertThat(scan(new DiscardedMetricTagsRule(), "Tags tags = Tags.empty().and(\"kind\", \"http\");")).isEmpty();
        assertThat(scan(new DecreasingMicrometerCounterRule(), "if (false) { registry.counter(\"c\").increment(-1); }"))
                .isEmpty();
    }

    @Test
    public void unrelatedApiAndCustomTypesDoNotBecomeMeters() {
        ScanContext context = sample("""
                import demo.MeterRegistry;
                import demo.Timer;
                import demo.Counter;
                class Controller {
                    public void custom(MeterRegistry registry, Timer timer, Counter count, String userId) {
                        registry.counter("x", "who", userId);
                        timer.record(-10);
                        count.increment(-1);
                        Timer.builder("app").publishPercentiles(95).register(registry);
                    }
                }
                """);
        for (EnterpriseRule rule : List.of(new HighCardinalityMetricTagRule(), new NegativeTimerDurationRule(),
                new DecreasingMicrometerCounterRule(), new OutOfRangePercentileRule())) {
            assertThat(rule.checkContext(context)).isEmpty();
        }
    }

    @Test
    public void laterTagValuesReplaceEarlierAssignmentsWithoutErasingOtherKeys() {
        HighCardinalityMetricTagRule rule = new HighCardinalityMetricTagRule();
        String builder = "Timer.builder(\"work\").tag(\"id\", userId).tag(\"id\", \"all\").register(registry);";
        assertThat(scan(rule, builder)).isEmpty();
        assertThat(scan(rule, builder.replace("\"id\", \"all\"", "\"segment\", \"all\""))).hasSize(1);
        assertThat(scan(rule, "Counter.builder(\"work\").tag(\"id\", \"all\").tag(\"id\", userId)"
                + ".register(registry);")).hasSize(1);
    }

    @Test
    public void followsOnlyMutationsOfTheRegisteredBuilder() {
        String setup = "Timer.Builder a = Timer.builder(\"one\"); Timer.Builder b = Timer.builder(\"two\");"
                + "Timer.Builder alias = a; alias.tag(\"route\", userId);";
        HighCardinalityMetricTagRule rule = new HighCardinalityMetricTagRule();
        assertThat(scan(rule, setup + "a.register(registry);")).hasSize(1);
        assertThat(scan(rule, setup + "b.register(registry);")).isEmpty();
        String state = "Gauge.Builder<AtomicLong> gauge = Gauge.builder(\"n\", new AtomicLong(), AtomicLong::get);"
                + "gauge.strongReference(false); gauge.strongReference(true);";
        EphemeralGaugeStateRule weak = new EphemeralGaugeStateRule();
        assertThat(scan(weak, state + "gauge.register(registry);")).isEmpty();
        assertThat(scan(weak, state + "gauge.strongReference(false); gauge.register(registry);")).hasSize(1);
        assertThat(scan(new MissingMetricTagValueRule(), "Timer.Builder b = Timer.builder(\"work\");"
                + "b.tags(\"kind\", \"http\", \"route\"); b.register(registry);")).hasSize(1);
    }

    @Test
    public void bindsOnlyMatchingLocalCallsAndDoesNotContaminateASecondCaller() {
        String source = """
                import io.micrometer.core.instrument.MeterRegistry;
                class Load {
                    private void report(MeterRegistry r, String item) { r.counter("work", "label", item); }
                    private String name(String value) { return "app." + value; }
                    private String pass(String value) { return value; }
                    public void receive(MeterRegistry r, String requestId) {
                        report(r, requestId);
                        r.counter(name(requestId));
                        r.counter(name("all"));
                        r.summary("jobs", "id", pass(requestId));
                        r.summary("jobs", "id", pass("bounded"));
                    }
                }
                """;
        ScanContext context = sample(source);
        assertThat(new HighCardinalityMetricTagRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(3, 10);
        assertThat(new UnboundedMetricNameRule().checkContext(context)).extracting(Violation::line).containsExactly(8);
        assertThat(new HighCardinalityMetricTagRule().checkContext(sample(source
                .replace("report(r, requestId)", "report(r, \"known\")")
                .replace("return value;", "return \"stable\";")))).isEmpty();
    }

    @Test
    public void onlyExplicitPrometheusRegistriesRequireIdenticalSetsOfTagNames() {
        PrometheusTagKeyMismatchRule rule = new PrometheusTagKeyMismatchRule();
        String order = "registry.counter(\"hits\", \"user\", \"one\");";
        String changed = "registry.counter(\"hits\", \"client\", \"two\");";
        String prom = HEAD.replace("MeterRegistry registry", "io.micrometer.prometheusmetrics.PrometheusMeterRegistry registry");
        assertThat(scan(rule, order + changed)).isEmpty();
        assertThat(rule.checkContext(sample(prom.formatted(order + changed)))).hasSize(1);
        assertThat(rule.checkContext(sample(prom.formatted(order + changed.replace("client", "user"))))).isEmpty();
        assertThat(rule.checkContext(sample(prom.formatted(order + changed.replace("registry", "other"))))).isEmpty();
        assertThat(rule.checkContext(sample(prom.formatted("if (valid) { " + order + " } else { " + changed + " }"))))
                .isEmpty();
        String ignored = "registry.config().meterFilter(MeterFilter.ignoreTags(\"client\", \"user\"));";
        assertThat(rule.checkContext(sample(prom.formatted(ignored + order + changed)))).isEmpty();
    }

    @Test
    public void commonTagsMustPrecedeTheFirstRegistrationOnTheSameRegistry() {
        LateCommonMetricTagsRule rule = new LateCommonMetricTagsRule();
        String filter = "registry.config().commonTags(\"system\", \"checkout\");";
        String registration = "Timer.builder(\"processing\").register(registry);";
        assertThat(scan(rule, registration + filter)).hasSize(1);
        assertThat(scan(rule, filter + registration)).isEmpty();
        assertThat(scan(rule, registration + "registry.clear();" + filter)).isEmpty();
        assertThat(scan(rule, registration + filter.replace("registry", "other"))).isEmpty();
        assertThat(scan(rule, "if (valid) { " + registration + " } " + filter)).isEmpty();
    }

    @Test
    public void registeringANewGaugeDoesNotReplaceTheObservedObject() {
        ReboundGaugeStateRule rule = new ReboundGaugeStateRule();
        String first = "AtomicLong a = new AtomicLong(); AtomicLong b = new AtomicLong();"
                + "AtomicLong copy = a; registry.gauge(\"queue\", copy);";
        String second = "registry.gauge(\"queue\", b); keep(a,b);";
        assertThat(scan(rule, first + second)).hasSize(1);
        assertThat(scan(rule, first + second.replace("queue", "queue.waiting"))).isEmpty();
        assertThat(scan(rule, first + second.replace(", b);", ", a);"))).isEmpty();
        assertThat(scan(rule, first + "registry.clear();" + second)).isEmpty();
        assertThat(scan(rule, first + second.replace("registry", "other"))).isEmpty();
    }
}
