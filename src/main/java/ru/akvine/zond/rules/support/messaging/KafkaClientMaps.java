package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Role;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Value;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Восстанавливаем карту на момент передачи клиенту, без объединения двух producer-фабрик. */
public final class KafkaClientMaps {
    private static final String APACHE = "org.apache.kafka.clients.";
    private static final String SPRING = "org.springframework.kafka.core.";
    private static final Map<String, String> CLIENTS = Map.of(
            "KafkaProducer", APACHE + "producer.KafkaProducer",
            "ProducerConfig", APACHE + "producer.ProducerConfig",
            "KafkaConsumer", APACHE + "consumer.KafkaConsumer",
            "ConsumerConfig", APACHE + "consumer.ConsumerConfig",
            "DefaultKafkaProducerFactory", SPRING + "DefaultKafkaProducerFactory",
            "DefaultKafkaConsumerFactory", SPRING + "DefaultKafkaConsumerFactory");
    private static final Set<String> CONFIGS = Set.of(APACHE + "producer.ProducerConfig",
            APACHE + "consumer.ConsumerConfig", APACHE + "CommonClientConfigs");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "getProperty", "containsKey", "isEmpty",
            "size", "containsValue", "toString", "equals", "hashCode");
    private final Review scan;

    private KafkaClientMaps(Review scan) {
        this.scan = scan;
    }

    public static void add(Review scan, List<KafkaSettings> result) {
        if (!ProjectWords.hasAny(scan.context().sources(), CLIENTS.keySet())) {
            return;
        }
        KafkaClientMaps collector = new KafkaClientMaps(scan);
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class)
                .forEach(creation -> collector.add(creation, result)));
    }

    private void add(ObjectCreationExpr creation, List<KafkaSettings> result) {
        String name = creation.getType().getNameAsString();
        String qualified = CLIENTS.get(name);
        if (qualified == null || creation.getArguments().isEmpty() || TestClasses.isInside(creation)
                || !LibraryTypes.compatible(creation, name, qualified)) {
            return;
        }
        Node scope = Nodes.enclosingCallable(creation).orElse(null);
        if (scope != null && ConstantValues.isUnreachable(creation, scope)) {
            return;
        }
        Map<String, Value> values = snapshot(creation.getArgument(0), creation, 0);
        if (!values.isEmpty()) {
            Role role = name.contains("Producer") ? Role.PRODUCER : Role.CONSUMER;
            result.add(new KafkaSettings(role, Map.copyOf(values), null));
        }
    }

    private Map<String, Value> snapshot(Expression source, Node site, int depth) {
        Expression target = Nodes.unwrap(source);
        Map<String, Value> result = new HashMap<>();
        if (depth > 5) {
            return result;
        }
        if (target instanceof MethodCallExpr call) {
            factory(call, result, depth);
        } else if (target instanceof ObjectCreationExpr creation && creation.getArguments().size() == 1
                && Set.of("HashMap", "LinkedHashMap", "ConcurrentHashMap", "TreeMap").contains(
                        creation.getType().getNameAsString())) {
            result.putAll(snapshot(creation.getArgument(0), creation, depth + 1));
        } else if (LocalTypes.aliasRoot(target).orElse(null) instanceof VariableDeclarator owner
                && !ConstantValues.isReassigned(owner)) {
            Node scope = Nodes.enclosingCallable(site).orElse(null);
            if (scope != null && Nodes.isInside(owner, scope)) {
                owner.getInitializer().ifPresent(init -> result.putAll(snapshot(init, owner, depth + 1)));
                for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
                    if (Evidence.before(call, site) && !Nodes.isInNestedScope(call, scope)
                            && !ConstantValues.isUnreachable(call, scope)) {
                        update(result, call, site, owner, depth);
                    }
                }
            }
        }
        return result;
    }

    private void factory(MethodCallExpr call, Map<String, Value> result, int depth) {
        if (Set.of("Map", "java.util.Map", "Collections", "java.util.Collections").contains(Evidence.receiver(call))) {
            if (Evidence.named(call, "copyOf", "unmodifiableMap") && call.getArguments().size() == 1) {
                result.putAll(snapshot(call.getArgument(0), call, depth + 1));
            } else if (Evidence.named(call, "of", "singletonMap")) {
                for (int i = 1; i < call.getArguments().size(); i += 2) {
                    put(result, call.getArgument(i - 1), call.getArgument(i), false);
                }
            } else if (Evidence.named(call, "ofEntries")) {
                for (Expression entry : call.getArguments()) {
                    if (entry instanceof MethodCallExpr pair && Evidence.named(pair, "entry")
                            && pair.getArguments().size() == 2) {
                        put(result, pair.getArgument(0), pair.getArgument(1), false);
                    }
                }
            }
            return;
        }
        List<MethodDeclaration> targets = scan.graph().targetsOf(call);
        if (targets.size() != 1) {
            return;
        }
        MethodDeclaration method = targets.getFirst();
        if (!scan.graph().isExact(call) && !isLocalFactory(call, method)) {
            return;
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class).stream()
                .filter(exit -> !Nodes.isInNestedScope(exit, method)).limit(2).toList();
        if (returns.size() == 1) {
            ReturnStmt exit = returns.getFirst();
            exit.getExpression().ifPresent(value -> result.putAll(snapshot(value, exit, depth + 1)));
        }
    }

    private boolean isLocalFactory(MethodCallExpr call, MethodDeclaration target) {
        return (target.isPrivate() || target.isStatic() || target.isFinal()) && target.getParameters().isEmpty()
                && call.getArguments().isEmpty() && call.getScope().map(Expression::isThisExpr).orElse(true)
                && Messaging.ownerOf(call).filter(owner -> owner == target.getParentNode().orElse(null)).isPresent();
    }

    private void update(Map<String, Value> result, MethodCallExpr call, Node site, VariableDeclarator owner, int depth) {
        if (call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) != owner) {
            if (call.getArguments().stream().anyMatch(arg -> LocalTypes.aliasRoot(arg).orElse(null) == owner)
                    && !Evidence.named(call, "copyOf", "unmodifiableMap")) {
                result.clear();
            }
            return;
        }
        boolean uncertain = Branches.isConditionalBefore(call, site);
        if (Evidence.named(call, "put", "setProperty") && call.getArguments().size() == 2) {
            put(result, call.getArgument(0), call.getArgument(1), uncertain);
        } else if (Evidence.named(call, "remove", "replace", "compute", "merge") && !call.getArguments().isEmpty()) {
            put(result, call.getArgument(0), call.getArgument(0), true);
        } else if (Evidence.named(call, "putAll") && call.getArguments().size() == 1) {
            Map<String, Value> added = snapshot(call.getArgument(0), call, depth + 1);
            if (added.isEmpty()) {
                result.clear();
            } else if (uncertain) {
                added.keySet().forEach(result::remove);
            } else {
                result.putAll(added);
            }
        } else if (!READS.contains(call.getNameAsString())) {
            result.clear();
        }
    }

    private void put(Map<String, Value> result, Expression key, Expression value, boolean uncertain) {
        String name = key(key);
        if (name.isEmpty()) {
            result.clear();
        } else if (uncertain) {
            result.remove(name);
        } else {
            String text = ConstantValues.evaluate(value).map(Object::toString).orElse("");
            result.put(name, new Value(text.trim(), null, key, true));
        }
    }

    public static String key(Expression key) {
        String literal = ConstantValues.evaluate(key).filter(String.class::isInstance).map(Object::toString).orElse("");
        if (!literal.isEmpty()) {
            return literal;
        }
        String text = Nodes.text(key);
        int dot = text.lastIndexOf('.');
        String constant = text.substring(dot + 1);
        if (!constant.endsWith("_CONFIG")) {
            return "";
        }
        for (String config : CONFIGS) {
            String name = config.substring(config.lastIndexOf('.') + 1);
            if (dot >= 0 && (text.startsWith(config + ".") || text.startsWith(name + ".")
                    && LibraryTypes.compatible(key, name, config))
                    || dot < 0 && key.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> item.isStatic() && (item.getNameAsString().equals(config + "." + constant)
                            || item.isAsterisk() && item.getNameAsString().equals(config)))) {
                return constant.substring(0, constant.length() - "_CONFIG".length())
                        .toLowerCase(Locale.ROOT).replace('_', '.');
            }
        }
        return "";
    }
}
