package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Условия небольших методов, проверяющих ключ в том же поле текущего объекта. */
public final class MapLookupGuards {
    private MapLookupGuards() {}

    public static boolean proves(MethodCallExpr get, Expression check, Boolean truth, boolean nullWritten) {
        if (!(check instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || call.getScope().filter(scope -> !scope.isThisExpr()
                        || scope.asThisExpr().getTypeName().isPresent()).isPresent()
                || !call.getArgument(0).equals(get.getArgument(0))
                || !(get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator map)
                || !(map.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || call.findAncestor(TypeDeclaration.class).orElse(null) != owner) {
            return false;
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(call.getNameAsString());
        if (candidates.size() != 1) {
            return false;
        }
        MethodDeclaration helper = candidates.getFirst();
        if (helper.getParameters().size() != 1 || helper.getParameter(0).isVarArgs()
                || helper.getBody().isEmpty() || helper.getBody().get().getStatements().size() != 1) {
            return false;
        }
        Parameter key = helper.getParameter(0);
        Statement body = helper.getBody().get().getStatement(0);
        if (truth != null && body instanceof ReturnStmt result && result.getExpression().isPresent()) {
            return provesCondition(result.getExpression().get(), truth, map, key, nullWritten)
                    && !concurrentRemoval(owner, map);
        }
        // Если условие бросает исключение, за вызовом проверяем противоположную ветку.
        return truth == null && body instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                && throwsDirectly(branch.getThenStmt())
                && provesCondition(branch.getCondition(), false, map, key, nullWritten)
                && !concurrentRemoval(owner, map);
    }

    // Проверка и чтение — две операции. Между ними фоновая задача может удалить запись,
    // в том числе через представление entrySet() или keySet().
    private static boolean concurrentRemoval(TypeDeclaration<?> owner, VariableDeclarator map) {
        return owner.getMethods().stream().filter(method -> Annotations.hasAny(method, Set.of("Async", "Scheduled")))
                .anyMatch(method -> method.findFirst(MethodCallExpr.class, call -> removes(call, map)).isPresent());
    }

    private static boolean removes(MethodCallExpr call, VariableDeclarator map) {
        if (!Set.of("clear", "remove", "removeIf", "removeAll", "retainAll").contains(call.getNameAsString())) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope instanceof MethodCallExpr view && Set.of("entrySet", "keySet", "values").contains(view.getNameAsString())) {
            scope = view.getScope().orElse(null);
        }
        return scope != null && LocalTypes.findDeclaration(scope).orElse(null) == map;
    }

    // Приватный обработчик может получать ключи исключительно при обходе той же коллекции,
    // по которой при инициализации построена карта. Другой вызов снимает эту гарантию.
    public static boolean iteratesInitializedKeys(MethodCallExpr get) {
        if (!(LocalTypes.findDeclaration(get.getArgument(0)).orElse(null) instanceof Parameter key)
                || !(key.getParentNode().orElse(null) instanceof MethodDeclaration consumer) || !consumer.isPrivate()
                || consumer.getParameters().size() != 1 || !(consumer.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !(get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator map)
                || !(map.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()) {
            return false;
        }
        String name = consumer.getNameAsString();
        List<MethodReferenceExpr> references = owner.findAll(MethodReferenceExpr.class,
                reference -> reference.getIdentifier().equals(name));
        if (references.size() != 1 || !references.getFirst().getScope().isThisExpr()
                || !(references.getFirst().getParentNode().orElse(null) instanceof MethodCallExpr loop)
                || !loop.getNameAsString().equals("forEach")
                || !(loop.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator keys)
                || !(keys.getParentNode().orElse(null) instanceof FieldDeclaration source) || !source.isPrivate()
                || owner.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals(name)
                        || removes(call, map) || removes(call, keys)).isPresent()) {
            return false;
        }
        return owner.getMethods().stream().filter(method -> Annotations.has(method, "PostConstruct"))
                .flatMap(method -> method.getBody().stream())
                .flatMap(body -> body.getStatements().stream())
                .anyMatch(statement -> initializesAll(statement, keys, map));
    }

    private static boolean initializesAll(Statement statement, VariableDeclarator keys, VariableDeclarator map) {
        if (!statement.isExpressionStmt()
                || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr loop)
                || !loop.getNameAsString().equals("forEach") || loop.getArguments().size() != 1
                || loop.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != keys
                || !(loop.getArgument(0) instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        List<Statement> statements = lambda.getBody() instanceof BlockStmt block
                ? block.getStatements() : List.of(lambda.getBody());
        for (Statement step : statements) {
            if (!step.isExpressionStmt()) {
                return false;
            }
            if (step.asExpressionStmt().getExpression() instanceof MethodCallExpr put
                    && put.getNameAsString().equals("put") && put.getArguments().size() == 2
                    && put.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == map
                    && LocalTypes.findDeclaration(put.getArgument(0)).orElse(null) == lambda.getParameter(0)
                    && !Nodes.unwrap(put.getArgument(1)).isNullLiteralExpr()) {
                return true;
            }
        }
        return false;
    }

    private static boolean throwsDirectly(Statement then) {
        return then instanceof ThrowStmt || then instanceof BlockStmt block
                && block.getStatements().size() == 1 && block.getStatement(0) instanceof ThrowStmt;
    }

    private static boolean provesCondition(Expression condition, boolean truth, Node map, Parameter key,
            boolean nullWritten) {
        return Guards.implies(condition, truth, (test, positive) -> {
            if (test instanceof MethodCallExpr contains) {
                return positive && !nullWritten && sameLookup(contains, "containsKey", map, key);
            }
            if (!(test instanceof BinaryExpr comparison)
                    || comparison.getOperator() != (positive ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
                return false;
            }
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            return left.isNullLiteralExpr() && sameLookup(right, "get", map, key)
                    || right.isNullLiteralExpr() && sameLookup(left, "get", map, key);
        });
    }

    private static boolean sameLookup(Expression expression, String operation, Node map, Parameter key) {
        return expression instanceof MethodCallExpr call && call.getNameAsString().equals(operation)
                && call.getArguments().size() == 1 && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == key
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == map;
    }
}
