package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

/** Перехват NoSuchElementException именно во время чтения Optional. */
public final class OptionalFailures {
    private static final Set<String> CATCHING = Set.of("NoSuchElementException", "RuntimeException", "Exception", "Throwable");
    private static final Set<String> IMMEDIATE = Set.of("forEach", "forEachOrdered", "ifPresent", "ifPresentOrElse",
            "orElseGet", "orElseThrow", "computeIfAbsent", "computeIfPresent", "compute", "merge", "replaceAll",
            "removeIf", "anyMatch", "noneMatch", "allMatch", "reduce", "collect", "sort");
    private static final Set<String> PIPELINE = Set.of("map", "flatMap", "filter", "peek", "mapToInt", "mapToLong",
            "mapToDouble", "mapToObj", "mapMulti", "takeWhile", "dropWhile", "sorted");
    private static final Set<String> TERMINALS = Set.of("toList", "toArray", "count", "min", "max", "findFirst",
            "findAny", "sum", "summaryStatistics", "average");
    private static final Set<String> OPTIONALS = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");

    private OptionalFailures() {
    }

    public static boolean handled(Node site) {
        CatchClause clause = CodeContexts.catchingClause(site, CATCHING).orElse(null);
        if (clause == null || !jdkException(clause.getParameter().getType())) {
            return false;
        }
        Node attempt = clause.getParentNode().orElse(null);
        for (Node owner = site; owner != null && owner != attempt; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr lambda && !immediate(lambda)) {
                return false;
            }
        }
        ArgumentFacts facts = new ArgumentFacts();
        return clause.getBody().findFirst(ThrowStmt.class, statement ->
                rethrows(statement, clause)
                        && !Nodes.isInNestedScope(statement, clause)
                        && facts.reachable(statement, clause)).isEmpty();
    }

    public static boolean rethrows(ThrowStmt statement, CatchClause clause) {
        Expression value = LocalTypes.initialExpression(statement.getExpression());
        while (value.isCastExpr()) {
            value = LocalTypes.initialExpression(value.asCastExpr().getExpression());
        }
        if (LocalTypes.findDeclaration(value).orElse(null) == clause.getParameter()) {
            return true;
        }
        return LibraryTypes.isType(value, "java.util.NoSuchElementException");
    }

    public static boolean jdkException(Type type) {
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().anyMatch(OptionalFailures::jdkException);
        }
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String name = LocalTypes.typeName(type);
        String owner = (name.equals("NoSuchElementException") ? "java.util." : "java.lang.") + name;
        if (type.asClassOrInterfaceType().getScope().isPresent()) {
            return owner.equals(type.asClassOrInterfaceType().getNameWithScope());
        }
        return CATCHING.contains(name) && type.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> item.getNameAsString().endsWith("." + name) && !item.getNameAsString().equals(owner));
    }

    public static boolean immediate(LambdaExpr lambda) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
            return false;
        }
        String name = call.getNameAsString();
        if (IMMEDIATE.contains(name)) {
            return true;
        }
        if (!PIPELINE.contains(name)) {
            return false;
        }
        if (call.getScope().flatMap(LocalTypes::typeOf).filter(OPTIONALS::contains).isPresent()) {
            return true;
        }
        return StreamChains.callsAfter(call).stream().map(MethodCallExpr::getNameAsString)
                .anyMatch(method -> TERMINALS.contains(method) || IMMEDIATE.contains(method));
    }
}
