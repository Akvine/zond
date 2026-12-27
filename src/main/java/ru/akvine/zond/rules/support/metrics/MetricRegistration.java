package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Одна регистрация, включая цепь настройки builder, фактический реестр и исходный объект Gauge. */
public record MetricRegistration(String kind, MethodCallExpr site, Expression registry, Expression name,
                                 MetricTags tags, Optional<Expression> state, boolean strong,
                                 List<MethodCallExpr> options) {
    public static Optional<MetricRegistration> parse(MethodCallExpr site) {
        if (Evidence.named(site, "register")) {
            return builder(site);
        }
        String kind = MetricTypes.direct(site);
        if (kind.isEmpty()) {
            return Optional.empty();
        }
        MetricTags tags = new MetricTags();
        Optional<Expression> state = Optional.empty();
        int count = site.getArguments().size();
        if (kind.equals("Gauge") && count >= 2) {
            boolean tagged = count >= 4 || count == 3 && iterable(site.getArgument(1));
            if (tagged) {
                tags.add(List.of(site.getArgument(1)));
            }
            state = Optional.of(site.getArgument(tagged ? 2 : 1));
        } else {
            tags.add(site.getArguments().subList(1, count));
        }
        return Optional.of(new MetricRegistration(kind, site, site.getScope().orElseThrow(), site.getArgument(0),
                tags, state, false, List.of()));
    }

    private static boolean iterable(Expression argument) {
        if (MetricTypes.tags(argument)) {
            return true;
        }
        String type = LocalTypes.typeOf(argument).orElse("");
        return Set.of("List", "Set", "Iterable", "Collection").contains(type);
    }

    private static Optional<MetricRegistration> builder(MethodCallExpr site) {
        if (site.getArguments().size() != 1 || site.getScope().isEmpty()) {
            return Optional.empty();
        }
        List<MethodCallExpr> options = new ArrayList<>();
        MethodCallExpr current = site;
        while (options.size() < 32 && current.getScope().isPresent()
                && LocalTypes.initialExpression(current.getScope().get()) instanceof MethodCallExpr previous) {
            current = previous;
            if (Evidence.named(current, "builder")) {
                break;
            }
            options.add(current);
        }
        String kind = MetricTypes.builder(current);
        if (kind.isEmpty()) {
            return Optional.empty();
        }
        Collections.reverse(options);
        includeMutations(current, site, options);
        MetricTags tags = new MetricTags();
        boolean strong = false;
        for (MethodCallExpr option : options) {
            if (Evidence.named(option, "tag", "tags")) {
                tags.add(option.getArguments());
            } else if (Evidence.named(option, "strongReference") && option.getArguments().size() == 1) {
                strong = ConstantValues.condition(option.getArgument(0)).orElse(true);
            }
        }
        Optional<Expression> state = Optional.empty();
        if ((kind.equals("Gauge") || kind.equals("TimeGauge")) && current.getArguments().size() >= 3) {
            state = Optional.of(current.getArgument(1));
        }
        return Optional.of(new MetricRegistration(kind, site, site.getArgument(0), current.getArgument(0),
                tags, state, strong, List.copyOf(options)));
    }

    private static void includeMutations(MethodCallExpr builder, MethodCallExpr site, List<MethodCallExpr> options) {
        if (Evidence.assigned(builder).isEmpty()
                && options.stream().noneMatch(option -> Evidence.assigned(option).isPresent())) {
            return;
        }
        Evidence.method(site).ifPresent(method -> {
            Evidence.inside(method)
                    .filter(call -> Evidence.named(call, "tag", "tags", "publishPercentiles", "strongReference"))
                    .filter(call -> Evidence.before(builder, call) && Evidence.before(call, site))
                    .filter(call -> !Branches.isConditionalBefore(call, site))
                    .filter(call -> MetricTypes.start(call) == builder)
                    .filter(call -> options.stream().noneMatch(other -> other == call))
                    .forEach(options::add);
            options.sort(Comparator.comparing(option -> option.getEnd().orElse(com.github.javaparser.Position.HOME)));
        });
    }
}
