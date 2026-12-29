package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code map.containsKey(key)} и следом {@code map.get(key)} или {@code map.put(key, ...)} с тем же ключом.
 * Ключ ищется в карте дважды: хеш считается два раза, а в {@code TreeMap} дважды проходится дерево.
 * У карты есть операции, которые делают то же одним обращением: {@code get} с проверкой на null,
 * {@code getOrDefault}, {@code putIfAbsent}, {@code computeIfAbsent}, {@code merge}.
 * <p>
 * О конкурентных картах говорит jr:172: там пара отдельных вызовов - уже не потеря времени, а гонка.
 */
@Component
public class MapDoubleLookupRule extends AbstractRule {
    private static final String CONTAINS_KEY = "containsKey";
    private static final String GET = "get";
    private static final String PUT = "put";
    private static final String THIS_PREFIX = "this.";
    private static final Set<String> MAP_TYPES = Set.of(
            "Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap", "NavigableMap", "EnumMap", "IdentityHashMap",
            "WeakHashMap", "Hashtable");

    @Override
    public String code() {
        return RuleCodes.MAP_DOUBLE_LOOKUP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет двойной поиск в Map: containsKey() и следом get() или put() с тем же ключом";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr check : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!CONTAINS_KEY.equals(check.getNameAsString()) || check.getArguments().size() != 1
                    || check.getScope().isEmpty() || TestClasses.isInside(check) || !isPlainMap(check.getScope().get())) {
                continue;
            }
            MapLookups lookups = new MapLookups(check);
            List<MethodCallExpr> repeats = lookups.repeats();
            if (!repeats.isEmpty()) {
                violations.add(violation(sourceFile, check.getName(), message(check, repeats, lookups)));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public boolean isPlainMap(Expression map) {
        Expression origin = LocalTypes.aliasReference(map);
        return LocalTypes.findDeclaration(origin).flatMap(LocalTypes::declaredType).filter(MAP_TYPES::contains).isPresent()
                && !CollectionKinds.isConcurrentMap(origin);
    }

    public String message(MethodCallExpr check, List<MethodCallExpr> repeats, MapLookups lookups) {
        List<MethodCallExpr> puts = repeats.stream().filter(call -> PUT.equals(call.getNameAsString())).toList();
        String repeat = shown(repeats.getFirst());
        String start = "'" + Nodes.text(check) + "' и следом '" + repeat + "' ищут ключ в карте дважды: ";
        // map.put(key, map.get(key) + 1): новое значение считается из старого
        boolean accumulates = puts.stream()
                .anyMatch(put -> repeats.stream().anyMatch(read -> read.getNameAsString().equals(GET)
                        && Nodes.isInside(read, put.getArgument(1))));
        if (accumulates) {
            return start + "значение обновляется из прежнего - это делает одна операция merge, например"
                    + " map.merge(key, 1, Integer::sum), либо compute";
        }
        if (puts.stream().anyMatch(lookups::ifAbsent)) {
            return start + "значение кладут, только если ключа нет - это делает putIfAbsent, а когда значение дорого"
                    + " создавать - computeIfAbsent(key, k -> ...): он сам вернет значение, и отдельный get"
                    + " не понадобится. Проверьте семантику null и побочные эффекты создания значения";
        }
        if (!puts.isEmpty()) {
            return start + "значение заменяют, только если ключ есть - это делает replace(key, value) либо"
                    + " computeIfPresent";
        }
        if (repeats.getFirst().getNameAsString().equals("remove")) {
            return start + "используйте результат remove(key), если значение null и отсутствие ключа равнозначны";
        }
        return start + "возьмите значение одним вызовом и проверьте его на null (value = map.get(key);"
                + " if (value != null)) либо используйте getOrDefault; пара нужна, только если в карте хранят null";
    }

    public String shown(MethodCallExpr call) {
        return PUT.equals(call.getNameAsString())
                ? receiver(call) + "." + PUT + "(" + call.getArgument(0) + ", ...)"
                : Nodes.text(call);
    }

    // values и this.values - одна и та же карта
    public String receiver(MethodCallExpr call) {
        String scope = call.getScope().map(Expression::toString).orElse("");
        return scope.startsWith(THIS_PREFIX) ? scope.substring(THIS_PREFIX.length()) : scope;
    }
}
