package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LookupLoop;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** Полный перебор ради ключа, для которого в этой же Map уже есть индекс. */
public record MapKeyProbe(Node place, String key) {
    private static final Set<String> DIFFERENT_EQUALITY = Set.of("IdentityHashMap", "SortedMap", "TreeMap",
            "NavigableMap", "ConcurrentSkipListMap", "ConcurrentNavigableMap");
    private static final Set<String> PREDICATES = Set.of("filter", "anyMatch", "noneMatch");

    public static MapKeyProbe loop(IteratedMap map, ForEachStmt loop) {
        LookupLoop pattern = LookupLoop.of(loop).orElse(null);
        if (pattern == null) {
            return null;
        }
        Expression test = Nodes.unwrap(pattern.condition());
        if (pattern.skipMismatch()) {
            if (!(test instanceof UnaryExpr negative) || negative.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                return null;
            }
            test = Nodes.unwrap(negative.getExpression());
        }
        return equality(map, loop, loop.getVariable().getVariable(0), test);
    }

    public static MapKeyProbe each(IteratedMap map, MethodCallExpr call, Expression action) {
        if (!(action instanceof LambdaExpr lambda) || lambda.getParameters().isEmpty()) {
            return null;
        }
        Statement body = lambda.getBody();
        if (body.isBlockStmt() && body.asBlockStmt().getStatements().size() == 1) {
            body = body.asBlockStmt().getStatement(0);
        }
        if (!(body instanceof IfStmt branch) || branch.getElseStmt().isPresent() || branch.getThenStmt().isEmptyStmt()) {
            return null;
        }
        return equality(map, call, lambda.getParameter(0), Nodes.unwrap(branch.getCondition()));
    }

    public static MapKeyProbe stream(IteratedMap map, MethodCallExpr stream) {
        MethodCallExpr operation = StreamDemand.nextCall(stream);
        if (operation == null || operation.getArguments().size() != 1
                || !PREDICATES.contains(operation.getNameAsString())) {
            return null;
        }
        Expression function = LocalTypes.initialExpression(operation.getArgument(0));
        if (function instanceof MethodReferenceExpr reference && !map.entries() && reference.getIdentifier().equals("equals")) {
            String name = MethodReferences.receiverName(reference);
            Node value = name.isEmpty() ? null : LocalTypes.findDeclaration(reference, name).orElse(null);
            if (stable(value, operation) && compatible(map)) {
                return new MapKeyProbe(operation, name);
            }
        }
        if (!(function instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return null;
        }
        Expression condition = lambda.getExpressionBody().map(Nodes::unwrap).orElse(null);
        return equality(map, operation, lambda.getParameter(0), condition);
    }

    public static MapKeyProbe equality(IteratedMap map, Node site, Node element, Expression expression) {
        if (!(expression instanceof MethodCallExpr test) || !test.getNameAsString().equals("equals")) {
            return null;
        }
        Expression left;
        Expression right;
        if (test.getArguments().size() == 1 && test.getScope().isPresent()) {
            left = test.getScope().orElseThrow();
            right = test.getArgument(0);
        } else if (test.getArguments().size() == 2 && LibrarySymbols.on(test, "java.util.Objects")) {
            left = test.getArgument(0);
            right = test.getArgument(1);
        } else {
            return null;
        }
        Expression wanted = map.key(element, left) ? Nodes.unwrap(right)
                : map.key(element, right) ? Nodes.unwrap(left) : null;
        if (wanted == null || ConstantValues.isReassigned(element) || !compatible(map)) {
            return null;
        }
        // В сообщении оставляем только имя переменной, без литералов ключей.
        if (wanted.isLiteralExpr()) {
            return new MapKeyProbe(site, "");
        }
        if (!wanted.isNameExpr()) {
            return null;
        }
        Node declared = LocalTypes.findDeclaration(wanted).orElse(null);
        return declared != element && stable(declared, site)
                ? new MapKeyProbe(site, wanted.asNameExpr().getNameAsString()) : null;
    }

    public static boolean stable(Node value, Node site) {
        return value != null && !Nodes.isInside(value, site) && !ConstantValues.isReassigned(value)
                && (!(value.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isFinal());
    }

    public static boolean compatible(IteratedMap map) {
        Expression owner = map.owner();
        Type type = TraversalSource.runtimeType(owner, LocalTypes.initialExpression(owner));
        return type != null && !DIFFERENT_EQUALITY.contains(LocalTypes.typeName(type))
                && !MapAccessOrder.changesOrder(map);
    }

    public String advice() {
        String label = key.isEmpty() ? "" : " '" + key + "'";
        return "Для поиска одного ключа" + label + " код может проверить до N записей."
                + " Если сравнение ключей совпадает с семантикой карты, рассмотрите get или containsKey у исходной Map."
                + " Сохраните различие между отсутствующим ключом и значением null.";
    }
}
