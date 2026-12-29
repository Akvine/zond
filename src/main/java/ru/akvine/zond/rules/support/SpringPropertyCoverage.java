package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import org.springframework.core.env.Profiles;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Когда бин создаётся, его обязательная подстановка должна быть определена во всех допустимых профилях. */
public final class SpringPropertyCoverage {
    private static final Pattern NAME = Pattern.compile("[^\\s!&|()]+");
    private static final int MAX_UNBOUND_PROFILES = 10;

    private SpringPropertyCoverage() {
    }

    public static boolean guaranteed(AnnotationExpr injection, String key, Set<String> definingProfiles) {
        List<NodeWithAnnotations<?>> owners = new ArrayList<>();
        injection.findAncestor(TypeDeclaration.class).ifPresent(owners::add);
        injection.findAncestor(MethodDeclaration.class)
                .filter(method -> Annotations.has(method, "Bean"))
                .ifPresent(owners::add);

        List<Profiles> conditions = new ArrayList<>();
        Set<String> unknown = new HashSet<>();
        for (NodeWithAnnotations<?> owner : owners) {
            if (Annotations.findEffective(owner, Set.of("ConditionalOnProperty", "ConditionalOnBooleanProperty"))
                    .filter(condition -> AnnotationOrigin.matches(condition, "org.springframework.boot.autoconfigure.condition"))
                    .filter(condition -> requiresKey(condition, key)).isPresent()) {
                return true;
            }
            if (definingProfiles.isEmpty()) {
                continue;
            }
            AnnotationExpr profile = Annotations.findEffective(owner, Set.of("Profile"))
                    .filter(condition -> AnnotationOrigin.matches(condition, "org.springframework.context.annotation"))
                    .orElse(null);
            if (profile == null) {
                continue;
            }
            List<String> alternatives = SpringConditions.values(profile, "value");
            if (alternatives.isEmpty()) {
                return false;
            }
            for (String expression : alternatives) {
                if (expression.contains("$")) {
                    return false;
                }
                Matcher matcher = NAME.matcher(expression);
                while (matcher.find()) {
                    if (!definingProfiles.contains(matcher.group())) {
                        unknown.add(matcher.group());
                    }
                }
            }
            try {
                conditions.add(Profiles.of(alternatives.toArray(String[]::new)));
            } catch (IllegalArgumentException malformed) {
                return false;
            }
        }
        if (conditions.isEmpty() || unknown.size() > MAX_UNBOUND_PROFILES) {
            return false;
        }

        // Ищем контрпример. Все профили с определением ключа выключены, остальные
        // перебираются только среди упомянутых в аннотациях. Выражения разбирает Spring.
        List<String> names = List.copyOf(unknown);
        for (int mask = 0; mask < (1 << names.size()); mask++) {
            Set<String> active = new HashSet<>();
            for (int i = 0; i < names.size(); i++) {
                if ((mask & (1 << i)) != 0) {
                    active.add(names.get(i));
                }
            }
            if (conditions.stream().allMatch(condition -> condition.matches(active::contains))) {
                return false;
            }
        }
        return true;
    }

    public static boolean requiresKey(AnnotationExpr condition, String key) {
        for (Expression flag : AnnotationValues.expressions(condition, Set.of("matchIfMissing"))) {
            if (!flag.isBooleanLiteralExpr() || flag.asBooleanLiteralExpr().getValue()) {
                return false;
            }
        }
        String prefix = "";
        for (Expression value : AnnotationValues.expressions(condition, Set.of("prefix"))) {
            if (!value.isStringLiteralExpr()) {
                return false;
            }
            prefix = value.asStringLiteralExpr().asString().trim();
            if (!prefix.isEmpty() && !prefix.endsWith(".")) {
                prefix += ".";
            }
        }
        for (String name : SpringConditions.values(condition, "name", "value")) {
            if (PropertyDefinitions.matches(key, prefix + name)) {
                return true;
            }
        }
        return false;
    }
}
