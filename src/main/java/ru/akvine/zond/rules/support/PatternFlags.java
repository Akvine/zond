package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Интерпретирует только известные флаги Pattern. Неизвестный флаг может оказаться LITERAL. */
public final class PatternFlags {
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final Map<String, Integer> VALUES = Map.of(
            "CASE_INSENSITIVE", Pattern.CASE_INSENSITIVE, "MULTILINE", Pattern.MULTILINE,
            "DOTALL", Pattern.DOTALL, "LITERAL", Pattern.LITERAL, "COMMENTS", Pattern.COMMENTS,
            "UNICODE_CASE", Pattern.UNICODE_CASE, "UNIX_LINES", Pattern.UNIX_LINES,
            "CANON_EQ", Pattern.CANON_EQ, "UNICODE_CHARACTER_CLASS", Pattern.UNICODE_CHARACTER_CLASS);
    private static final int ALL_FLAGS = VALUES.values().stream().reduce(0, (a, b) -> a | b);

    private PatternFlags() {
    }

    public static boolean valid(int value) {
        return (value & ~ALL_FLAGS) == 0;
    }

    public static Optional<Integer> read(MethodCallExpr call) {
        if (call.getArguments().size() == 2 && call.getNameAsString().equals("compile")) {
            return read(Nodes.unwrap(call.getArgument(1)), 0);
        }
        return Optional.of(0);
    }

    private static Optional<Integer> read(Expression flag, int depth) {
        if (depth > 10) {
            return Optional.empty();
        }
        if (flag instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.BINARY_OR) {
            return read(Nodes.unwrap(binary.getLeft()), depth + 1).flatMap(left ->
                    read(Nodes.unwrap(binary.getRight()), depth + 1).map(right -> left | right));
        }
        if (flag instanceof FieldAccessExpr access && patternOwner(access.getScope())) {
            return Optional.ofNullable(VALUES.get(access.getNameAsString()));
        }
        if (flag.isNameExpr()) {
            String name = flag.asNameExpr().getNameAsString();
            if (LocalTypes.findDeclaration(flag).isEmpty()) {
                return flag.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .filter(ImportDeclaration::isStatic)
                        .anyMatch(item -> item.getNameAsString().equals(item.isAsterisk() ? PATTERN : PATTERN + "." + name)))
                        .map(unit -> VALUES.get(name));
            }
            Optional<VariableDeclarator> variable = LocalTypes.findDeclaration(flag)
                    .filter(VariableDeclarator.class::isInstance).map(VariableDeclarator.class::cast);
            return variable.filter(binding -> !ConstantValues.isReassigned(binding))
                    .filter(binding -> binding.getParentNode().filter(parent ->
                            parent instanceof FieldDeclaration field && !field.isFinal())
                            .isEmpty())
                    .flatMap(VariableDeclarator::getInitializer)
                    .flatMap(value -> read(Nodes.unwrap(value), depth + 1));
        }
        return ConstantValues.evaluate(flag)
                .filter(number -> number instanceof Integer || number instanceof Long)
                .map(Number.class::cast)
                .filter(number -> number.longValue() == number.intValue())
                .map(Number::intValue);
    }

    private static boolean patternOwner(Expression scope) {
        return scope.isFieldAccessExpr() && scope.toString().equals(PATTERN)
                || scope.isNameExpr() && "Pattern".equals(scope.asNameExpr().getNameAsString())
                && LocalTypes.findDeclaration(scope).isEmpty() && LibraryTypes.imported(scope, PATTERN, "Pattern");
    }
}
