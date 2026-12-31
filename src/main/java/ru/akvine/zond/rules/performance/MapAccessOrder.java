package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** В access-order LinkedHashMap успешный get переносит запись в конец и может нарушить текущий обход. */
public final class MapAccessOrder {
    private static final Set<String> SIMPLE_WRITES = Set.of("put", "putIfAbsent", "putFirst", "putLast");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "containsKey", "containsValue",
            "size", "isEmpty", "keySet", "entrySet", "values", "remove", "toString", "hashCode");

    private MapAccessOrder() {
    }

    public static boolean changesOrder(IteratedMap map) {
        if (!(LocalTypes.aliasRoot(map.owner()).orElse(null) instanceof VariableDeclarator variable)
                || variable.getInitializer().isEmpty()
                || variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal()) {
            return false;
        }
        Expression base = LocalTypes.initialExpression(TraversalSource.mapOwner(variable.getInitializer().orElseThrow()));
        if (!(base instanceof ObjectCreationExpr creation) || creation.getArguments().size() != 3
                || !LibraryTypes.compatible(creation.getType(), "java.util.LinkedHashMap")
                || !ConstantValues.evaluate(creation.getArgument(2)).filter(Boolean.TRUE::equals).isPresent()
                || creation.getAnonymousClassBody().isPresent() && creation.getAnonymousClassBody().orElseThrow().stream()
                        .anyMatch(member -> member.isMethodDeclaration()
                                && member.asMethodDeclaration().getNameAsString().equals("get"))) {
            return false;
        }
        return !GuardedSize.atMost(variable, map.view(), 1) && !atMostOne(variable, map.view());
    }

    /** Единственный элемент уже последний. Для неизвестных записей и внешних вызовов строгой границы нет. */
    public static boolean atMostOne(VariableDeclarator map, MethodCallExpr iteration) {
        if (map.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return false;
        }
        Node scope = Nodes.localBindingScope(map).orElse(null);
        if (scope == null) {
            return false;
        }
        int additions = 0;
        for (NameExpr value : scope.findAll(NameExpr.class)) {
            if (!Evidence.between(map, value, iteration) || LocalTypes.aliasRoot(value).orElse(null) != map) {
                continue;
            }
            Node parent = value.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (parent instanceof ObjectCreationExpr copy && copy.getAnonymousClassBody().isEmpty()
                    && (LibraryTypes.compatible(copy.getType(), "java.util.HashMap")
                    || LibraryTypes.compatible(copy.getType(), "java.util.LinkedHashMap"))) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call)) {
                return false;
            }
            String name = call.getNameAsString();
            if (call.getScope().orElse(null) != value) {
                if ((name.equals("unmodifiableMap") || name.equals("synchronizedMap"))
                        && LibrarySymbols.on(call, "java.util.Collections")) {
                    continue;
                }
                return false;
            }
            if (READS.contains(name)) {
                continue;
            }
            if (!SIMPLE_WRITES.contains(name) || Loops.isRepeated(call) || ++additions > 1) {
                return false;
            }
        }
        return true;
    }
}
