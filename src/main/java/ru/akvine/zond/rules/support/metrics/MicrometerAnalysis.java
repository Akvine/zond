package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Точки регистрации и записи показаний разделяют распознавание конкретного API и индекс мест вызова. */
public final class MicrometerAnalysis {
    public enum Kind {
        TAG, NAME, SNAPSHOT, WEAK, DECREASE, NEGATIVE_TIME, LOST_TAG, ARITY, COLLISION, PERCENTILE,
        NEGATIVE_SIZE, KEYS, LATE, DUPLICATE_GAUGE
    }

    public record Finding(Kind kind, Node site, String detail) {
    }

    private final List<Finding> findings = new ArrayList<>();
    private final MetricIdentities identities = new MetricIdentities();

    private MicrometerAnalysis(Review scan) {
        scan.calls("counter", "timer", "summary", "gauge", "gaugeCollectionSize", "gaugeMapSize", "register")
                .flatMap(site -> MetricRegistration.parse(site).stream())
                .filter(registration -> MetricTypes.active(registration.site()))
                .forEach(this::registration);
        scan.calls("commonTags").filter(MetricTypes::active)
                .flatMap(call -> identities.lateTags(call).stream()).forEach(findings::add);
        scan.calls("record", "increment").filter(call -> !call.getArguments().isEmpty()).forEach(this::measurement);
        scan.calls("and").filter(Evidence::discarded)
                .filter(call -> call.getScope().filter(MetricTypes::tags).isPresent())
                .filter(MetricTypes::active)
                .forEach(call -> findings.add(new Finding(Kind.LOST_TAG, call,
                        "Tags.and возвращает новый набор. Передайте результат в метрику или сохраните его")));
    }

    public static void inspect(Review scan, Kind kind) {
        MicrometerAnalysis analysis = scan.context().indexes().module(MicrometerAnalysis.class,
                () -> new MicrometerAnalysis(scan));
        for (Finding finding : analysis.findings) {
            if (finding.kind() == kind) {
                scan.reportAt(finding.site(), finding.detail());
            }
        }
    }

    private void registration(MetricRegistration registration) {
        Optional<Node> invalid = registration.tags().unpaired();
        if (invalid.isPresent()) {
            findings.add(new Finding(Kind.ARITY, invalid.get(),
                    "Укажите ключ и значение для каждого тега, иначе регистрация завершится исключением"));
            return;
        }
        identities.conflict(registration).ifPresent(problem -> findings.add(problem));
        if (MetricCardinality.unbounded(registration.name()) && !MetricCardinality.bounded(registration, null)) {
            findings.add(new Finding(Kind.NAME, registration.name(),
                    "Задайте единое имя метрики. Индивидуальные идентификаторы перенесите в трассировку"));
        }
        for (MetricTags.Attribute tag : registration.tags().attributes()) {
            if (MetricCardinality.unbounded(tag.value()) && !MetricCardinality.bounded(registration, tag.key())) {
                String key = tag.key() == null ? "" : " " + tag.key();
                findings.add(new Finding(Kind.TAG, tag.value(), "Метка" + key
                        + " может создавать отдельный ряд на каждый запрос. Используйте шаблон пути или категорию"));
            }
        }
        registration.state().ifPresent(state -> gauge(registration, state));
        for (MethodCallExpr option : registration.options()) {
            if (Evidence.named(option, "publishPercentiles")) {
                percentiles(option);
            }
        }
    }

    private void gauge(MetricRegistration registration, Expression state) {
        if (GaugeState.snapshot(state)) {
            findings.add(new Finding(Kind.SNAPSHOT, state, "Передайте сам наблюдаемый объект и функцию чтения"
                    + " или поставщик значения. Повторная регистрация с тем же идентификатором не заменяет объект"));
        } else if (GaugeState.ephemeral(registration, state)) {
            findings.add(new Finding(Kind.WEAK, state, "По умолчанию Gauge хранит слабую ссылку на состояние. "
                    + "После сборки мусора показания могут исчезнуть. Сохраните объект на время наблюдения"));
        }
    }

    private void percentiles(MethodCallExpr settings) {
        for (Expression argument : settings.getArguments()) {
            Number number = MetricTypes.number(argument);
            if (number != null && (number.doubleValue() < 0 || number.doubleValue() > 1)) {
                findings.add(new Finding(Kind.PERCENTILE, argument,
                        "Укажите квантиль в долях от 0 до 1. Для p99 передайте 0.99"));
                return;
            }
        }
    }

    private void measurement(MethodCallExpr call) {
        Expression amount = call.getArgument(0);
        Number number = MetricTypes.number(amount);
        if (number == null && LocalTypes.initialExpression(amount) instanceof MethodCallExpr duration
                && duration.getArguments().size() == 1
                && Evidence.named(duration, "ofDays", "ofHours", "ofMinutes", "ofSeconds", "ofMillis", "ofNanos")
                && LibrarySymbols.on(duration, "java.time.Duration")) {
            number = MetricTypes.number(duration.getArgument(0));
        }
        if (number == null || number.doubleValue() >= 0 || !MetricTypes.active(call)) {
            return;
        }
        if (Evidence.named(call, "increment") && MetricTypes.receiver(call, "Counter")) {
            findings.add(new Finding(Kind.DECREASE, amount, "Counter — монотонный счётчик. Для уменьшающейся величины "
                    + "используйте Gauge или раздельные счётчики операций"));
        } else if (Evidence.named(call, "record")) {
            if (MetricTypes.receiver(call, "Timer")) {
                findings.add(new Finding(Kind.NEGATIVE_TIME, amount, "Таймер не учитывает отрицательную длительность."
                        + " Проверьте порядок вычитания и единицу времени"));
            } else if (MetricTypes.receiver(call, "DistributionSummary")) {
                findings.add(new Finding(Kind.NEGATIVE_SIZE, amount,
                        "DistributionSummary пропустит отрицательную величину. Проверьте данные перед записью"));
            }
        }
    }
}
