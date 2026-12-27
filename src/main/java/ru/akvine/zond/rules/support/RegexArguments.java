package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Различает шаблон String.split(regex) и текст для Pattern.split(input). */
public final class RegexArguments {
    private static final String METACHARACTERS = "\\.[](){}|+*?^$";
    private static final Set<String> STRING_METHODS = Set.of("matches", "replaceAll", "replaceFirst", "split");

    private RegexArguments() {
    }

    public static Character separator(String pattern) {
        if (pattern.length() == 1 && METACHARACTERS.indexOf(pattern.charAt(0)) < 0) {
            return pattern.charAt(0);
        }
        if (pattern.length() == 2 && pattern.charAt(0) == '\\' && METACHARACTERS.indexOf(pattern.charAt(1)) >= 0) {
            return pattern.charAt(1);
        }
        return null;
    }

    public static boolean firstIsPattern(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (method.equals("compile") || method.equals("matches") && arguments == 2) {
            return arguments <= 2 && MethodCalls.isStaticCallOn(call, "java.util.regex.Pattern");
        }
        if (!STRING_METHODS.contains(method) || arguments > 2
                || method.startsWith("replace") && arguments != 2) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (scope.isStringLiteralExpr() || scope.isTextBlockLiteralExpr()) {
            return true;
        }
        if (scope instanceof MethodCallExpr factory && factory.getNameAsString().equals("compile")
                && MethodCalls.isStaticCallOn(factory, "java.util.regex.Pattern")) {
            return false;
        }
        return LocalTypes.typeOf(scope)
                .map(type -> type.equals("String") || type.equals("var") || type.equals("Object"))
                .orElseGet(() -> !Types.isDeclaredInProject(call));
    }
}
