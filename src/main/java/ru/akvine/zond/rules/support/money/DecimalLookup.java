package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Для HashMap и HashSet сравнение ключа выполняется по equals. У TreeMap и TreeSet другой контракт. */
public final class DecimalLookup {
    private static final Map<String, String> HASH_TYPES = Map.of(
            "HashMap", "java.util.HashMap", "LinkedHashMap", "java.util.LinkedHashMap",
            "HashSet", "java.util.HashSet", "LinkedHashSet", "java.util.LinkedHashSet",
            "ConcurrentHashMap", "java.util.concurrent.ConcurrentHashMap");
    private static final Set<String> OBSERVERS = Set.of("get", "getOrDefault", "contains", "containsKey",
            "isEmpty", "size", "containsValue");

    private DecimalLookup() {
    }

    public static void inspect(Review scan) {
        if (!ProjectWords.of(scan.context().sources()).contains("BigDecimal")) {
            return;
        }
        scan.calls("get", "getOrDefault", "contains", "containsKey")
                .filter(call -> !call.getArguments().isEmpty() && call.getScope().isPresent())
                .forEach(call -> check(scan, call));
    }

    private static void check(Review scan, MethodCallExpr call) {
        Expression key = call.getArgument(0);
        if (!DecimalValues.decimal(key)) {
            return;
        }
        BigDecimal requested = DecimalValues.amount(key);
        if (requested == null) {
            return;
        }
        MethodDeclaration owner = Evidence.method(call).orElse(null);
        if (owner == null || ConstantValues.isUnreachable(call, owner)) {
            return;
        }
        Expression container = LocalTypes.initialExpression(call.getScope().orElseThrow());
        List<BigDecimal> entries = container instanceof MethodCallExpr factory
                ? factoryKeys(factory, call) : localKeys(container, owner, call);
        if (entries.contains(requested)) {
            return;
        }
        entries.stream().filter(stored -> stored.compareTo(requested) == 0).findFirst().ifPresent(stored ->
                scan.report(call, "Численно равный ключ BigDecimal имеет масштаб " + stored.scale()
                        + ", а ключ поиска — " + requested.scale() + ". Поиск по equals его не найдёт. "
                        + "Проверьте единый масштаб при записи и чтении"));
    }

    private static List<BigDecimal> factoryKeys(MethodCallExpr factory, MethodCallExpr lookup) {
        boolean set = Evidence.named(lookup, "contains");
        if (!Evidence.named(factory, "of") || !LibrarySymbols.on(factory, set ? "java.util.Set" : "java.util.Map")) {
            return List.of();
        }
        List<BigDecimal> entries = new ArrayList<>();
        for (int i = 0; i < factory.getArguments().size(); i += set ? 1 : 2) {
            BigDecimal stored = DecimalValues.amount(factory.getArgument(i));
            if (stored == null) {
                return List.of();
            }
            entries.add(stored);
        }
        return entries;
    }

    private static List<BigDecimal> localKeys(Expression value, MethodDeclaration method, MethodCallExpr lookup) {
        if (!(value instanceof ObjectCreationExpr object) || !object.getArguments().isEmpty()
                || object.getAnonymousClassBody().isPresent()
                || !(ValueOrigins.parent(value) instanceof VariableDeclarator local)
                || !Nodes.isInside(local, method) || ConstantValues.isReassigned(local)) {
            return List.of();
        }
        String type = object.getType().getNameAsString();
        boolean set = type.endsWith("Set");
        if (!HASH_TYPES.containsKey(type) || !LibraryTypes.compatible(object, type, HASH_TYPES.get(type))
                || set != Evidence.named(lookup, "contains")) {
            return List.of();
        }
        List<BigDecimal> entries = new ArrayList<>();
        for (NameExpr use : method.findAll(NameExpr.class)) {
            if (!Evidence.before(use, lookup) || !local.getNameAsString().equals(use.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != local || ConstantValues.isUnreachable(use, method)) {
                continue;
            }
            if (!(ValueOrigins.parent(use) instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || Nodes.unwrap(call.getScope().orElseThrow()) != use || Nodes.isInNestedScope(call, method)) {
                // Ссылка ушла в другой метод или объект, состав коллекции неизвестен.
                return List.of();
            }
            if (OBSERVERS.contains(call.getNameAsString())) {
                continue;
            }
            if (!Evidence.named(call, set ? "add" : "put") || call.getArguments().size() != (set ? 1 : 2)
                    || Branches.guardedBeforeOnNormalPath(call, lookup)) {
                return List.of();
            }
            BigDecimal amount = DecimalValues.amount(call.getArgument(0));
            if (amount == null) {
                return List.of();
            }
            entries.add(amount);
        }
        return entries;
    }
}
