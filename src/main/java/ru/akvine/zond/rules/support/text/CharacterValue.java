package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Происхождение значения определяет его диапазон. В chars() приходят char, в codePoints() возможны пары. */
public record CharacterValue(Expression symbol, MethodCallExpr read, boolean fullPoint) {
    private static final Set<String> READS = Set.of("charAt", "codePointAt", "codePointBefore");
    private static final Set<String> PRESERVING = Set.of("filter", "peek", "limit", "skip", "sorted",
            "distinct", "sequential", "parallel", "unordered", "takeWhile", "dropWhile");
    private static final Set<String> INT_CALLBACKS = Set.of("forEach", "forEachOrdered", "map", "mapToObj",
            "mapToLong", "mapToDouble", "filter", "allMatch", "noneMatch", "anyMatch", "peek");

    public static CharacterValue identify(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        Expression root = LocalTypes.initialExpression(value);
        if (root instanceof MethodCallExpr call && READS.contains(call.getNameAsString())
                && call.getArguments().size() == 1 && readsString(call)) {
            return new CharacterValue(value, call, !call.getNameAsString().equals("charAt"));
        }
        if (!(root instanceof NameExpr)) {
            return null;
        }
        Node declared = LocalTypes.findDeclaration(root).orElse(null);
        if (declared instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)
                && variable.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop
                && LocalTypes.initialExpression(loop.getIterable()) instanceof MethodCallExpr chars
                && chars.getNameAsString().equals("toCharArray") && chars.getArguments().isEmpty() && readsString(chars)) {
            return new CharacterValue(value, chars, false);
        }
        if (declared instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)
                && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr step
                && INT_CALLBACKS.contains(step.getNameAsString())) {
            MethodCallExpr source = stream(step);
            if (source != null) {
                return new CharacterValue(value, source, source.getNameAsString().equals("codePoints"));
            }
        }
        return null;
    }

    public static boolean readsString(MethodCallExpr call) {
        return call.getScope().filter(scope -> scope.isStringLiteralExpr()
                || LibraryTypes.isType(scope, "java.lang.String")).isPresent();
    }

    public static MethodCallExpr stream(MethodCallExpr step) {
        Expression prior = step.getScope().orElse(null);
        for (int level = 0; level < 12 && prior != null; level++) {
            if (!(LocalTypes.initialExpression(prior) instanceof MethodCallExpr call)) {
                break;
            }
            String name = call.getNameAsString();
            if ((name.equals("codePoints") || name.equals("chars")) && call.getArguments().isEmpty()) {
                return readsString(call) ? call : null;
            }
            if (!PRESERVING.contains(name)) {
                return null;
            }
            prior = call.getScope().orElse(null);
        }
        return null;
    }

    public boolean same(Expression other) {
        if (TextValues.same(other, symbol)) {
            return true;
        }
        Expression previous = LocalTypes.initialExpression(other);
        if (previous == read) {
            return true;
        }
        if (!(previous instanceof MethodCallExpr call) || !call.getNameAsString().equals(read.getNameAsString())
                || call.getArguments().size() != 1 || read.getArguments().size() != 1
                || call.getScope().filter(scope -> TextValues.same(scope, read.getScope().orElseThrow())).isEmpty()) {
            return false;
        }
        Expression first = call.getArgument(0);
        Expression second = read.getArgument(0);
        return TextValues.same(first, second) || first.isIntegerLiteralExpr() && first.equals(second);
    }
}
