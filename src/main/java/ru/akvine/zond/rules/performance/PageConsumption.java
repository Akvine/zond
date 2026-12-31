package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Точный итог нужен не для всех операций Page. Передача за границу известного кода сохраняет контракт Page. */
public final class PageConsumption {
    private static final Set<String> ROWS = Set.of("getContent", "getNumberOfElements", "hasContent",
            "iterator", "spliterator", "isEmpty", "forEach", "toList", "toSet", "stream", "parallelStream",
            "get", "filter", "flatMap", "and", "getSize", "getNumber", "getSort", "getPageable",
            "isFirst", "hasPrevious", "previousPageable", "previousOrFirstPageable");
    private static final Set<String> NAVIGATION = Set.of("hasNext", "isLast", "nextPageable", "nextOrLastPageable");
    private final CallGraph graph;
    private int remaining = 128;

    public PageConsumption(CallGraph graph) {
        this.graph = graph;
    }

    public enum Need {
        UNUSED, ROWS_ONLY, SLICE, TOTAL_OR_ESCAPE;

        public Need merge(Need other) {
            return ordinal() >= other.ordinal() ? this : other;
        }
    }

    public record Caller(MethodCallExpr site, Caller outer) {
        public static Caller of(List<CallGraph.Invocation> route) {
            Caller caller = null;
            for (CallGraph.Invocation hop : route) {
                caller = new Caller(hop.site(), caller);
            }
            return caller;
        }
    }

    public Need inspect(Expression page, Caller caller) {
        if (--remaining < 0) {
            return Need.TOTAL_OR_ESCAPE;
        }
        Node parent = page.getParentNode().orElse(null);
        if (parent instanceof EnclosedExpr || parent instanceof CastExpr || parent instanceof ConditionalExpr) {
            return inspect((Expression) parent, caller);
        }
        if (parent instanceof VariableDeclarator local && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            return reads(local, local, caller);
        }
        if (parent instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getValue() == page && assignment.getTarget().isNameExpr()) {
            Node target = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
            if (target instanceof Parameter || target instanceof VariableDeclarator local
                    && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                return reads(target, assignment, caller).merge(inspect(assignment, caller));
            }
        }
        if (parent instanceof MethodCallExpr call) {
            if (call.getScope().orElse(null) != page) {
                return argument(page, call, caller);
            }
            return call.getNameAsString().equals("map") ? inspect(call, caller) : operation(call.getNameAsString());
        }
        if (parent instanceof MethodReferenceExpr reference) {
            return PageReferences.active(reference, Nodes.enclosingCallable(reference).orElse(null))
                    ? operation(reference.getIdentifier()) : Need.UNUSED;
        }
        if (parent instanceof ForEachStmt loop && loop.getIterable() == page) {
            return Need.ROWS_ONLY;
        }
        if (parent instanceof BinaryExpr test && (test.getLeft().isNullLiteralExpr() || test.getRight().isNullLiteralExpr())) {
            return Need.ROWS_ONLY;
        }
        if (parent instanceof ReturnStmt && caller != null) {
            return inspect(caller.site(), caller.outer());
        }
        if (parent instanceof ExpressionStmt statement && !(statement.getParentNode().orElse(null) instanceof LambdaExpr)) {
            return Need.UNUSED;
        }
        return Need.TOTAL_OR_ESCAPE;
    }

    public Need reads(Node declaration, Node write, Caller caller) {
        List<Expression> reads = PageReferences.reads(declaration, write);
        if (reads == null) {
            return Need.TOTAL_OR_ESCAPE;
        }
        Need need = Need.UNUSED;
        for (Expression read : reads) {
            Need use = read instanceof MethodReferenceExpr reference
                    ? operation(reference.getIdentifier()) : inspect(read, caller);
            need = need.merge(use);
            if (need == Need.TOTAL_OR_ESCAPE) {
                break;
            }
        }
        return need;
    }

    public static Need operation(String name) {
        if (ROWS.contains(name)) {
            return Need.ROWS_ONLY;
        }
        return NAVIGATION.contains(name) ? Need.SLICE : Need.TOTAL_OR_ESCAPE;
    }

    public Need argument(Expression page, MethodCallExpr call, Caller caller) {
        if (!call.getArguments().isEmpty() && call.getArgument(0) == page) {
            String name = call.getNameAsString();
            if ((name.equals("of") || name.equals("ofNullable")) && LibrarySymbols.on(call, "java.util.Optional")) {
                return optional(call, caller);
            }
            if (name.equals("requireNonNull") && LibrarySymbols.on(call, "java.util.Objects")) {
                return inspect(call, caller);
            }
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1) {
            return Need.TOTAL_OR_ESCAPE;
        }
        MethodDeclaration method = targets.getFirst();
        if (method.getBody().isEmpty() || method.getParameters().size() != call.getArguments().size()) {
            return Need.TOTAL_OR_ESCAPE;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (call.getArgument(i) == page && !parameter.isVarArgs()) {
                return reads(parameter, parameter, new Caller(call, caller));
            }
        }
        return Need.TOTAL_OR_ESCAPE;
    }

    public Need optional(MethodCallExpr creation, Caller caller) {
        if (!(creation.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getArguments().isEmpty()
                || call.getScope().orElse(null) != creation) {
            return Need.TOTAL_OR_ESCAPE;
        }
        String method = call.getNameAsString();
        if (!method.equals("map") && !method.equals("ifPresent") && !method.equals("ifPresentOrElse")) {
            return Need.TOTAL_OR_ESCAPE;
        }
        Expression action = Nodes.unwrap(call.getArgument(0));
        if (action instanceof MethodReferenceExpr reference) {
            return operation(reference.getIdentifier());
        }
        if (action instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            Parameter page = lambda.getParameter(0);
            return reads(page, page, caller);
        }
        return Need.TOTAL_OR_ESCAPE;
    }
}
