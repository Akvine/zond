package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

/** Точка разбора строки, значение которой доходит до сравнения без подмены или арифметики. */
public record FloatingInput(MethodCallExpr parse, String type, boolean constantNaN) {
    private static final int MAX_DEPTH = 10;
    private static final int MAX_SOURCES = 64;

    public static boolean candidate(MethodCallExpr call) {
        if (call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return false;
        }
        String method = call.getNameAsString();
        return method.equals("parseDouble") || method.equals("parseFloat")
                || method.equals("valueOf") && (MethodCalls.isType(call.getScope().get(), "Double")
                || MethodCalls.isType(call.getScope().get(), "Float"));
    }

    public static Optional<FloatingInput> from(Expression expression) {
        MethodCallExpr call = origin(expression);
        if (call == null || !candidate(call)) {
            return Optional.empty();
        }
        String type = MethodCalls.isType(call.getScope().orElseThrow(), "Double") ? "Double" : "Float";
        if (!MethodCalls.isStaticCallOn(call, "java.lang." + type)) {
            return Optional.empty();
        }
        if (ConstantValues.isUnreachable(call, Nodes.enclosingCallable(call).orElse(null))) {
            return Optional.empty();
        }
        Expression text = call.getArgument(0);
        Optional<String> literal = NumericText.literal(text);
        if (literal.isPresent()) {
            String value = literal.get().trim();
            boolean nan = value.equals("NaN") || value.equals("+NaN") || value.equals("-NaN");
            return nan ? Optional.of(new FloatingInput(call, type, true)) : Optional.empty();
        }
        if (call.getNameAsString().equals("valueOf") && LocalTypes.typeOf(text).filter("String"::equals).isEmpty()) {
            return Optional.empty();
        }
        if (NumericText.check(call) == NumericText.Result.VALID) {
            return Optional.empty();
        }
        return Optional.of(new FloatingInput(call, type, false));
    }

    public boolean same(Expression expression) {
        MethodCallExpr other = origin(expression);
        if (other == parse) {
            return true;
        }
        if (other == null || !candidate(other) || !MethodCalls.isStaticCallOn(other, "java.lang." + type)) {
            return false;
        }
        // Повторный разбор того же неизменённого String детерминирован. Два вызова getter могут дать разные данные.
        Expression text = Nodes.unwrap(parse.getArgument(0));
        Expression otherText = Nodes.unwrap(other.getArgument(0));
        if (!text.isNameExpr() || !otherText.isNameExpr()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(text).orElse(null);
        return (declared instanceof Parameter || declared instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                && LocalTypes.findDeclaration(otherText).orElse(null) == declared
                && LocalTypes.declaredType(declared).filter("String"::equals).isPresent()
                && !ConstantValues.isReassigned(declared);
    }

    private static MethodCallExpr origin(Expression expression) {
        return origin(expression, MAX_DEPTH, new IdentityHashMap<>());
    }

    private static MethodCallExpr origin(Expression expression, int remaining, Map<Expression, MethodCallExpr> known) {
        if (remaining <= 0 || known.size() >= MAX_SOURCES) {
            return null;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof MethodCallExpr call) {
            if (call.getArguments().isEmpty() && call.getScope().isPresent()
                    && (call.getNameAsString().equals("floatValue") || call.getNameAsString().equals("doubleValue"))) {
                return origin(call.getScope().get(), remaining - 1, known);
            }
            return call;
        }
        if (!(value instanceof NameExpr name)) {
            return null;
        }
        if (known.containsKey(name)) {
            return known.get(name);
        }
        known.put(name, null);
        MethodCallExpr source = resolveName(name, remaining, known);
        known.put(name, source);
        return source;
    }

    private static MethodCallExpr resolveName(NameExpr name, int remaining, Map<Expression, MethodCallExpr> known) {
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (!(declared instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return null;
        }
        if (!ConstantValues.isReassigned(variable)) {
            return variable.getInitializer().map(initial -> origin(initial, remaining - 1, known)).orElse(null);
        }
        Node owner = Nodes.enclosingCallable(name).orElse(null);
        if (owner == null) {
            return null;
        }
        Set<Node> definitions = ReachingDefinitions.of(owner).definitionsOf(name).orElse(Set.of());
        MethodCallExpr found = null;
        for (Node definition : definitions) {
            Expression initial = definition instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    ? assignment.getValue() : definition == variable ? variable.getInitializer().orElse(null) : null;
            if (definition == variable && (initial == null || initial.isNullLiteralExpr())) {
                continue;
            }
            MethodCallExpr parsed = initial == null ? null : origin(initial, remaining - 1, known);
            if (parsed == null || found != null && found != parsed) {
                return null;
            }
            found = parsed;
        }
        return found;
    }
}
