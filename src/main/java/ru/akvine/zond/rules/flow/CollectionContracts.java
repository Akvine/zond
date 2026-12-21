package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.FlowObservations.IS_EMPTY_CALL;

/** Контракты библиотечных коллекций и представлений без преобразования элементов. */
public final class CollectionContracts {
    private static final String SPRING_COLLECTIONS = "org.springframework.util.CollectionUtils";
    private static final String COLLECTORS = "java.util.stream.Collectors";

    private CollectionContracts() {
    }

    public static boolean springEmptyCheck(MethodCallExpr call) {
        return call.getNameAsString().equals("isEmpty") && call.getArguments().size() == 1
                && call.getArgument(0).isNameExpr() && MethodCalls.isStaticCallOn(call, SPRING_COLLECTIONS)
                && LibraryTypes.imported(call, SPRING_COLLECTIONS, "CollectionUtils");
    }

    public static boolean nonEmpty(Expression iterable, FlowState state) {
        if (!state.hasFacts()) {
            return false;
        }
        Expression source = Nodes.unwrap(iterable);
        if (source instanceof MethodCallExpr call && LinearSources.mapView(call)) {
            source = call.getScope().orElseThrow();
        } else if (!(source instanceof NameExpr) || !LinearSources.isCollection(source)) {
            return false;
        }
        if (!(source instanceof NameExpr name)) {
            return false;
        }
        FlowValue empty = state.fact(name.getNameAsString() + IS_EMPTY_CALL);
        return empty != null && empty.isConstant(0);
    }

    public static boolean returnsCollection(MethodDeclaration method) {
        if (!method.isPrivate() || method.getBody().isEmpty()) {
            return false;
        }
        List<ReturnStmt> returns = method.getBody().get().findAll(ReturnStmt.class,
                statement -> !Nodes.isInNestedScope(statement, method));
        return !returns.isEmpty() && returns.stream().allMatch(result ->
                result.getExpression().filter(CollectionContracts::collects).isPresent());
    }

    private static boolean collects(Expression value) {
        if (!(Nodes.unwrap(value) instanceof MethodCallExpr call) || !call.getNameAsString().equals("collect")
                || call.getArguments().size() != 1 || !(call.getArgument(0) instanceof MethodCallExpr collector)
                || !MethodCalls.isStaticCallOn(collector, COLLECTORS)
                || !LibraryTypes.imported(collector, COLLECTORS, "Collectors")
                || call.getScope().isEmpty() || !stream(call.getScope().get())) {
            return false;
        }
        int arguments = collector.getArguments().size();
        return switch (collector.getNameAsString()) {
            case "toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet" -> arguments == 0;
            case "toMap", "toConcurrentMap", "toUnmodifiableMap" -> arguments == 2 || arguments == 3;
            default -> false;
        };
    }

    private static boolean stream(Expression source) {
        if (source instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getNameAsString().equals("stream") || call.getNameAsString().equals("parallelStream"))
                && call.getScope().filter(LinearSources::isCollection).isPresent()) {
            return true;
        }
        return Types.isKindOf(source, Set.of("java.util.stream.Stream")).orElse(false);
    }
}
