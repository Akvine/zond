package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Role;
import ru.akvine.zond.rules.support.messaging.KafkaSettings.Value;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public record KafkaListeners(List<Listener> listeners) {
    private static final Set<String> NAMES = Set.of("KafkaListener", "KafkaHandler");

    public record Listener(MethodDeclaration method, AnnotationExpr annotation, List<KafkaSettings> options,
            Map<String, Value> ignored) {
        public boolean customFactory() {
            String name = Evidence.member(annotation, "containerFactory");
            return !name.isEmpty() && !"kafkaListenerContainerFactory".equals(name);
        }
    }

    public static List<Listener> of(Review scan) {
        return scan.context().indexes().module(KafkaListeners.class, () -> build(scan)).listeners();
    }

    private static KafkaListeners build(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), NAMES)) {
            return new KafkaListeners(List.of());
        }
        List<Listener> result = new ArrayList<>();
        List<KafkaSettings> settings = KafkaSettings.consumers(scan).filter(c -> c.profile() != null).toList();
        scan.methods().filter(Messaging::isKafkaListener).filter(m -> !TestClasses.isInside(m)).forEach(method -> {
            AnnotationExpr annotation = Annotations.find(method, "KafkaListener").orElseGet(() ->
                    Messaging.ownerOf(method).flatMap(owner -> Annotations.find(owner, "KafkaListener")).orElse(null));
            if (annotation != null && AnnotationOrigin.matches(annotation, "org.springframework.kafka.annotation")) {
                result.add(resolve(scan, method, annotation, settings));
            }
        });
        return new KafkaListeners(List.copyOf(result));
    }

    private static Listener resolve(Review scan, MethodDeclaration method, AnnotationExpr annotation,
            List<KafkaSettings> settings) {
        Map<String, Value> overrides = new HashMap<>();
        Map<String, Value> ignored = new HashMap<>();
        boolean known = true;
        for (Expression expression : AnnotationValues.expressions(annotation, Set.of("properties"))) {
            String text = property(expression, scan);
            if (text == null || !parse(text, expression, overrides, ignored)) {
                known = false;
            }
        }
        for (String name : List.of("batch", "concurrency")) {
            for (Expression expr : AnnotationValues.expressions(annotation, Set.of(name))) {
                String raw = AnnotationValues.text(expr, scan.classes()).orElse("");
                overrides.put(name, new Value(raw, null, expr, true));
            }
        }
        List<KafkaSettings> options = new ArrayList<>();
        String factory = Evidence.member(annotation, "containerFactory");
        if (known && (factory.isEmpty() || "kafkaListenerContainerFactory".equals(factory))) {
            for (KafkaSettings base : settings) {
                if (sameApplication(scan, method, base)) {
                    Map<String, Value> effective = new HashMap<>();
                    base.settings().forEach((key, value) -> effective.put(key,
                            new Value(value.text(), value.property(), value.origin(), false)));
                    effective.putAll(overrides);
                    options.add(new KafkaSettings(Role.CONSUMER, Map.copyOf(effective), base.profile()));
                }
            }
        }
        if (known && options.isEmpty() && !overrides.isEmpty()) {
            options.add(new KafkaSettings(Role.CONSUMER, Map.copyOf(overrides), null));
        }
        return new Listener(method, annotation, List.copyOf(options), Map.copyOf(ignored));
    }

    public static boolean sameApplication(Review scan, MethodDeclaration method, KafkaSettings config) {
        Modules modules = Modules.of(scan.context().sources());
        if (!modules.hasSeveralApplications()) {
            return true;
        }
        return Modules.fileOf(method).map(file -> config.settings().values().stream()
                .filter(value -> value.property() != null)
                .noneMatch(value -> modules.areSeparate(file, value.property().file()))).orElse(false);
    }

    private static String property(Expression expression, Review scan) {
        String literal = AnnotationValues.text(expression, scan.classes()).orElse(null);
        if (literal != null) {
            return literal;
        }
        if (expression instanceof BinaryExpr pair && pair.getOperator() == BinaryExpr.Operator.PLUS) {
            String name = KafkaClientMaps.key(pair.getLeft());
            String value = AnnotationValues.text(pair.getRight(), scan.classes()).orElse(null);
            if (!name.isEmpty() && value != null) {
                return name + value;
            }
        }
        return ConstantValues.evaluate(expression).filter(String.class::isInstance).map(Object::toString).orElse(null);
    }

    private static boolean parse(String literal, Expression origin, Map<String, Value> overrides,
            Map<String, Value> ignored) {
        if (literal.isBlank() || literal.startsWith("${") || literal.startsWith("#{")) {
            return false;
        }
        Properties parsed = new Properties();
        try {
            parsed.load(new StringReader(literal));
        } catch (IOException | IllegalArgumentException malformed) {
            return false;
        }
        for (String key : parsed.stringPropertyNames()) {
            Value value = new Value(parsed.getProperty(key).trim(), null, origin, true);
            if ("group.id".equals(key) || "client.id".equals(key)) {
                ignored.put(key, value);
            } else {
                overrides.put(key, value);
            }
        }
        return true;
    }
}
