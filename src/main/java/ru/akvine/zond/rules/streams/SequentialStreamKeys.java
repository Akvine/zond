package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Номера из закрытого локального счётчика передаются фабрикой в ключ без преобразования. */
public final class SequentialStreamKeys {
    private static final Set<String> COUNTERS = Set.of("AtomicInteger", "AtomicLong");
    private static final Set<String> NEXT = Set.of("incrementAndGet", "getAndIncrement", "decrementAndGet", "getAndDecrement");

    private SequentialStreamKeys() {
    }

    public static boolean proves(Expression source, String property) {
        if (!source.isNameExpr()) {
            return false;
        }
        VariableDeclarator list = LocalTypes.stableLocal(source).orElse(null);
        if (list == null || !onlyUse(list, source.asNameExpr())
                || !(list.getInitializer().orElse(null) instanceof MethodCallExpr terminal)
                || !toList(terminal) || !(terminal.getScope().orElse(null) instanceof MethodCallExpr map)
                || !map.getNameAsString().equals("map") || map.getArguments().size() != 1
                || !(map.getArgument(0) instanceof LambdaExpr lambda)
                || !(lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr factory)) {
            return false;
        }
        for (int index = 0; index < factory.getArguments().size(); index++) {
            if (isSequence(factory.getArgument(index)) && copiesNumber(factory, index, property)) {
                return true;
            }
        }
        return false;
    }

    private static boolean toList(MethodCallExpr terminal) {
        if (terminal.getNameAsString().equals("toList")) {
            return terminal.getArguments().isEmpty();
        }
        return terminal.getNameAsString().equals("collect") && terminal.getArguments().size() == 1
                && terminal.getArgument(0) instanceof MethodCallExpr collector
                && collector.getNameAsString().equals("toList")
                && MethodCalls.isStaticCallOn(collector, "java.util.stream.Collectors");
    }

    private static boolean isSequence(Expression value) {
        if (!(value instanceof MethodCallExpr next) || !NEXT.contains(next.getNameAsString())
                || !next.getArguments().isEmpty() || !(next.getScope().orElse(null) instanceof NameExpr name)) {
            return false;
        }
        VariableDeclarator counter = LocalTypes.stableLocal(name).orElse(null);
        return counter != null && counter.getInitializer().filter(Expression::isObjectCreationExpr)
                .map(init -> init.asObjectCreationExpr().getType().getNameAsString()).filter(COUNTERS::contains).isPresent()
                && onlyUse(counter, name);
    }

    private static boolean onlyUse(VariableDeclarator declaration, NameExpr use) {
        Node scope = declaration.findAncestor(BlockStmt.class).orElse(null);
        return scope != null && scope.findFirst(NameExpr.class, other -> other != use
                && other.getNameAsString().equals(declaration.getNameAsString())
                && LocalTypes.findDeclaration(other).orElse(null) == declaration).isEmpty();
    }

    private static boolean copiesNumber(MethodCallExpr factory, int index, String property) {
        ProjectDeclarations declarations = ProjectDeclarations.of(factory);
        MethodDeclaration method = factory.getScope()
                .flatMap(scope -> declarations.find(scope.toString(), scope))
                .flatMap(owner -> MethodCalls.findCallee(factory, owner)).filter(MethodDeclaration::isStatic).orElse(null);
        if (method == null || index >= method.getParameters().size() || method.getBody().isEmpty()) {
            return false;
        }
        List<Statement> statements = method.getBody().get().getStatements();
        if (statements.size() < 3 || !(statements.getLast() instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof NameExpr returned)) {
            return false;
        }
        VariableDeclarator local = LocalTypes.stableLocal(returned).orElse(null);
        if (local == null || !statements.getFirst().isAncestorOf(local)
                || local.getInitializer().filter(Expression::isObjectCreationExpr).isEmpty()
                || !local.getType().isClassOrInterfaceType()) {
            return false;
        }
        String setter = "set" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
        String parameter = method.getParameter(index).getNameAsString();
        int copies = 0;
        for (Statement step : statements.subList(1, statements.size() - 1)) {
            if (!step.isExpressionStmt() || !(step.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                    || !call.getNameAsString().startsWith("set") || call.getArguments().size() != 1
                    || !call.getScope().filter(returned::equals).isPresent()) {
                return false;
            }
            if (call.getNameAsString().equals(setter)) {
                if (!call.getArgument(0).isNameExpr() || !call.getArgument(0).asNameExpr().getNameAsString().equals(parameter)) {
                    return false;
                }
                copies++;
            }
        }
        return copies == 1 && declarations.find(local.getTypeAsString(), local)
                .filter(ClassOrInterfaceDeclaration.class::isInstance).map(ClassOrInterfaceDeclaration.class::cast)
                .filter(type -> DirectProperties.simpleAccessors(type, property)).isPresent();
    }
}
