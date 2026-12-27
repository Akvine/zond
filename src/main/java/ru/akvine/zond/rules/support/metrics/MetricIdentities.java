package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.metrics.MicrometerAnalysis.Finding;
import ru.akvine.zond.rules.support.metrics.MicrometerAnalysis.Kind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Точное совпадение полного идентификатора и несовпадение формы меток — два разных контракта. */
public final class MetricIdentities {
    public record Key(String name, Map<String, String> tags) {
    }

    private final Map<Node, Map<Key, List<MetricRegistration>>> seen = new IdentityHashMap<>();
    private final Map<Node, List<MetricRegistration>> registrations = new IdentityHashMap<>();
    private final Map<Node, Map<String, List<MetricRegistration>>> prometheus = new IdentityHashMap<>();

    public Optional<Finding> conflict(MetricRegistration current) {
        Node root = Nodes.enclosingCallable(current.site()).orElse(null);
        if (root == null || Nodes.isInNestedScope(current.site(), root)) {
            return Optional.empty();
        }
        registrations.computeIfAbsent(root, ignored -> new ArrayList<>()).add(current);
        String name = MetricTypes.literal(current.name());
        if (name == null) {
            return Optional.empty();
        }
        Optional<Finding> keys = incompatibleKeys(root, name, current);
        if (keys.isPresent()) {
            return keys;
        }
        Map<String, String> tags = current.tags().constants().orElse(null);
        if (tags == null) {
            return Optional.empty();
        }
        List<MetricRegistration> entries = seen.computeIfAbsent(root, ignored -> new HashMap<>())
                .computeIfAbsent(new Key(name, tags), ignored -> new ArrayList<>());
        for (MetricRegistration known : entries) {
            boolean sameKind = current.kind().equals(known.kind());
            if (sameKind && !differentGauges(current, known) || !canMeet(known, current)) {
                continue;
            }
            boolean first = Evidence.before(known.site(), current.site());
            MetricRegistration earlier = first ? known : current;
            MetricRegistration later = first ? current : known;
            if (cleared(root, earlier, later.site())) {
                continue;
            }
            if (sameKind) {
                return Optional.of(new Finding(Kind.DUPLICATE_GAUGE, later.site(), "Для " + name
                        + " реестр продолжит читать первый объект. Обновляйте его или задайте другую метку"));
            }
            return Optional.of(new Finding(Kind.COLLISION, later.site(), "Для имени " + name
                    + " с теми же метками уже создаётся " + earlier.kind() + ". Для " + later.kind()
                    + " задайте другой идентификатор"));
        }
        entries.add(current);
        return Optional.empty();
    }

    private Optional<Finding> incompatibleKeys(Node root, String name, MetricRegistration current) {
        if (!MetricTypes.prometheus(current.registry()) || current.tags().keys().isEmpty()) {
            return Optional.empty();
        }
        List<MetricRegistration> records = prometheus.computeIfAbsent(root, ignored -> new HashMap<>())
                .computeIfAbsent(name, ignored -> new ArrayList<>());
        for (MetricRegistration known : records) {
            if (!current.kind().equals(known.kind()) || current.tags().keys().equals(known.tags().keys())
                    || !canMeet(known, current)) {
                continue;
            }
            boolean first = Evidence.before(known.site(), current.site());
            MetricRegistration earlier = first ? known : current;
            MethodCallExpr site = first ? current.site() : known.site();
            if (!cleared(root, earlier, site) && !filtered(root, current, site)) {
                return Optional.of(new Finding(Kind.KEYS, site, "Для " + name
                        + " используйте один набор ключей. В зависимости от версии реестр может "
                        + "отклонить вторую регистрацию или вывести предупреждение"));
            }
        }
        records.add(current);
        return Optional.empty();
    }

    public Optional<Finding> lateTags(MethodCallExpr call) {
        Node root = Nodes.enclosingCallable(call).orElse(null);
        Expression registry = call.getScope().filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .filter(config -> Evidence.named(config, "config")).flatMap(MethodCallExpr::getScope)
                .filter(MetricTypes::registry).orElse(null);
        if (root == null || registry == null || Nodes.isInNestedScope(call, root) || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        for (MetricRegistration registration : registrations.getOrDefault(root, List.of())) {
            if (sameRegistry(registration.registry(), registry) && Evidence.before(registration.site(), call)
                    && !Branches.isConditionalBefore(registration.site(), call) && !cleared(root, registration, call)) {
                return Optional.of(new Finding(Kind.LATE, call,
                        "Ранее зарегистрированные метрики не получат эти метки. Настройте общие метки до регистрации"));
            }
        }
        return Optional.empty();
    }

    private boolean differentGauges(MetricRegistration a, MetricRegistration b) {
        if (a.state().isEmpty() || b.state().isEmpty()) {
            return false;
        }
        Expression first = allocation(a.state().get());
        Expression second = allocation(b.state().get());
        return first != null && second != null && first != second;
    }

    private Expression allocation(Expression state) {
        Expression value = LocalTypes.initialExpression(state);
        if (value.isObjectCreationExpr()) {
            return value;
        }
        return LocalTypes.findDeclaration(value).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast)
                .filter(variable -> variable.getParentNode().filter(FieldDeclaration.class::isInstance)
                        .map(FieldDeclaration.class::cast).filter(FieldDeclaration::isFinal).isPresent())
                .flatMap(VariableDeclarator::getInitializer).filter(Expression::isObjectCreationExpr).orElse(null);
    }

    private boolean canMeet(MetricRegistration known, MetricRegistration current) {
        return !Branches.areExclusive(known.site(), current.site()) && sameRegistry(known.registry(), current.registry());
    }

    private boolean sameRegistry(Expression first, Expression second) {
        Node left = LocalTypes.aliasRoot(first).orElse(null);
        return left != null && left == LocalTypes.aliasRoot(second).orElse(null)
                && !ConstantValues.isReassigned(left);
    }

    private boolean cleared(Node root, MetricRegistration earlier, MethodCallExpr later) {
        return Evidence.inside(root).filter(call -> Evidence.named(call, "remove", "clear", "removeByPreFilterId"))
                .filter(call -> Evidence.between(earlier.site(), call, later))
                .anyMatch(call -> call.getScope().filter(scope -> sameRegistry(earlier.registry(), scope)).isPresent());
    }

    private boolean filtered(Node root, MetricRegistration registration, MethodCallExpr later) {
        return Evidence.inside(root).filter(call -> Evidence.named(call, "meterFilter") && Evidence.before(call, later))
                .anyMatch(call -> MetricCardinality.sameRegistry(call, registration.registry()));
    }
}
