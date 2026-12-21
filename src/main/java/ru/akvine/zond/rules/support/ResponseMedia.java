package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

public final class ResponseMedia {
    private static final Set<String> OUTPUT = Set.of("getWriter", "getOutputStream");

    private ResponseMedia() {
    }

    public static boolean writesJson(MethodCallExpr write) {
        Expression target = write.getScope().orElse(null);
        if (target == null) {
            return false;
        }
        Expression writer = LocalTypes.stableLocal(target).flatMap(variable -> variable.getInitializer()).orElse(target);
        if (!(writer instanceof MethodCallExpr output) || !OUTPUT.contains(output.getNameAsString())
                || !(output.getScope().orElse(null) instanceof NameExpr response)) {
            return false;
        }
        Statement current = write.findAncestor(Statement.class).orElse(null);
        if (current == null || !(current.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        // Последняя установка должна относиться к тому же ответу и выполняться безусловно.
        boolean json = false;
        for (Statement statement : block.getStatements()) {
            if (statement == current) {
                return json;
            }
            if (statement.findFirst(NameExpr.class, name -> name.getNameAsString()
                    .equals(response.getNameAsString())).isEmpty()) {
                continue;
            }
            if (statement == output.findAncestor(Statement.class).orElse(null)) {
                continue;
            }
            Optional<MethodCallExpr> setter = statement.toExpressionStmt()
                    .flatMap(item -> item.getExpression().toMethodCallExpr());
            json = setter.filter(call -> call.getScope().filter(Expression::isNameExpr)
                            .map(Expression::asNameExpr).filter(name -> AssertedValues.sameValue(name, response)).isPresent())
                    .flatMap(ResponseMedia::mediaType).filter(ResponseMedia::isJson).isPresent();
        }
        return false;
    }

    private static Optional<String> mediaType(MethodCallExpr call) {
        if (call.getNameAsString().equals("setContentType") && call.getArguments().size() == 1) {
            return StringLiterals.textOf(call.getArgument(0));
        }
        if (call.getNameAsString().equals("setHeader") && call.getArguments().size() == 2
                && StringLiterals.textOf(call.getArgument(0)).filter("Content-Type"::equalsIgnoreCase).isPresent()) {
            return StringLiterals.textOf(call.getArgument(1));
        }
        return Optional.empty();
    }

    private static boolean isJson(String type) {
        String media = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return media.equals("application/json") || media.startsWith("application/") && media.endsWith("+json");
    }
}
