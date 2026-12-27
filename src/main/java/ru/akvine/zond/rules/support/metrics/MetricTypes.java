package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.Map;
import java.util.Set;

/** Точки входа Micrometer. Одноимённые таймеры, счётчики и реестры проекта не создают сигналов. */
public final class MetricTypes {
    private static final String CORE = "io.micrometer.core.instrument.";
    private static final Map<String, String> REGISTRIES = Map.ofEntries(
            Map.entry("MeterRegistry", CORE + "MeterRegistry"),
            Map.entry("SimpleMeterRegistry", CORE + "simple.SimpleMeterRegistry"),
            Map.entry("CompositeMeterRegistry", CORE + "composite.CompositeMeterRegistry"),
            Map.entry("LoggingMeterRegistry", CORE + "logging.LoggingMeterRegistry"),
            Map.entry("StatsdMeterRegistry", "io.micrometer.statsd.StatsdMeterRegistry"),
            Map.entry("OtlpMeterRegistry", "io.micrometer.registry.otlp.OtlpMeterRegistry"),
            Map.entry("JmxMeterRegistry", "io.micrometer.jmx.JmxMeterRegistry"));
    private static final Map<String, String> ACCESSORS = Map.of(
            "timer", "Timer", "counter", "Counter", "summary", "DistributionSummary",
            "gauge", "Gauge", "gaugeCollectionSize", "Gauge", "gaugeMapSize", "Gauge");
    private static final Set<String> METERS = Set.of(
            "Gauge", "Timer", "DistributionSummary", "Counter", "LongTaskTimer", "TimeGauge",
            "FunctionCounter", "FunctionTimer");

    private MetricTypes() {
    }

    public static boolean active(Node node) {
        return !TestClasses.isInside(node) && Nodes.enclosingCallable(node)
                .filter(root -> ConstantValues.isUnreachable(node, root)).isEmpty();
    }

    public static boolean prometheus(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        return LibraryTypes.isType(value, "io.micrometer.prometheus.PrometheusMeterRegistry")
                || LibraryTypes.isType(value, "io.micrometer.prometheusmetrics.PrometheusMeterRegistry");
    }

    public static boolean registry(Expression input) {
        String name = LocalTypes.typeOf(input).orElse("");
        if (name.equals("PrometheusMeterRegistry")) {
            return LibraryTypes.isType(input, "io.micrometer.prometheus.PrometheusMeterRegistry")
                    || LibraryTypes.isType(input, "io.micrometer.prometheusmetrics.PrometheusMeterRegistry");
        }
        String owner = REGISTRIES.get(name);
        return owner != null && LibraryTypes.isType(input, owner);
    }

    public static String direct(MethodCallExpr call) {
        String kind = ACCESSORS.get(call.getNameAsString());
        if (kind == null || call.getArguments().isEmpty() || call.getScope().filter(MetricTypes::registry).isEmpty()) {
            return "";
        }
        return kind;
    }

    public static String builder(MethodCallExpr call) {
        if (!Evidence.named(call, "builder") || call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return "";
        }
        Expression scope = call.getScope().get();
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr()) {
            return "";
        }
        String name = scope.isNameExpr() ? scope.asNameExpr().getNameAsString() : scope.asFieldAccessExpr().getNameAsString();
        return METERS.contains(name) && owner(scope, name) ? name : "";
    }

    public static boolean owner(Expression value, String name) {
        String qualifiedName = CORE + name;
        String simple = name.substring(name.lastIndexOf('.') + 1);
        if (value.isFieldAccessExpr()) {
            return value.toString().equals(qualifiedName);
        }
        return value.isNameExpr() && value.asNameExpr().getNameAsString().equals(simple)
                && LocalTypes.findDeclaration(value).isEmpty() && LibraryTypes.imported(value, qualifiedName, simple);
    }

    public static boolean receiver(MethodCallExpr call, String expected) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return false;
        }
        Expression value = LocalTypes.initialExpression(scope);
        if (value instanceof MethodCallExpr invocation) {
            if (expected.equals(direct(invocation))) {
                return true;
            }
            if (Evidence.named(invocation, "register")) {
                MethodCallExpr builder = start(invocation);
                return expected.equals(builder(builder));
            }
        }
        return LibraryTypes.isType(scope, CORE + expected);
    }

    public static MethodCallExpr start(MethodCallExpr call) {
        MethodCallExpr current = call;
        for (int step = 0; step < 32; step++) {
            if (current.getScope().isEmpty()
                    || !(LocalTypes.initialExpression(current.getScope().get()) instanceof MethodCallExpr previous)) {
                break;
            }
            current = previous;
        }
        return current;
    }

    public static boolean tags(Expression value) {
        if (LibraryTypes.isType(value, CORE + "Tags")) {
            return true;
        }
        Expression source = LocalTypes.initialExpression(value);
        return source instanceof MethodCallExpr call && start(call).getScope().filter(scope -> owner(scope, "Tags")).isPresent();
    }

    public static String literal(Expression expression) {
        return ConstantValues.evaluate(LocalTypes.initialExpression(expression))
                .filter(String.class::isInstance).map(String.class::cast).orElse(null);
    }

    public static Number number(Expression expression) {
        return ConstantValues.evaluate(LocalTypes.initialExpression(expression))
                .filter(Number.class::isInstance).map(Number.class::cast).orElse(null);
    }
}
