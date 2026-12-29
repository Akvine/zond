package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Длина JDBC LOB неотрицательна. Повторный вызов после записи в объект может вернуть другое число. */
public record JdbcLobLength(MethodCallExpr read, Node receiver) {
    public static boolean matches(MethodCallExpr call) {
        if (!call.getNameAsString().equals("length") || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        String type = LocalTypes.typeOf(scope).orElse("");
        return switch (type) {
            case "Blob", "Clob", "NClob" -> LibraryTypes.isType(scope, "java.sql." + type);
            case "SerialBlob", "SerialClob" -> LibraryTypes.isType(scope,
                    "javax.sql.rowset.serial." + type);
            default -> false;
        };
    }

    public static JdbcLobLength of(Expression expression) {
        if (!(expression instanceof MethodCallExpr call) || !matches(call)) {
            return null;
        }
        Node declared = LocalTypes.aliasRoot(call.getScope().orElseThrow()).orElse(null);
        return InclusiveArrayBound.stable(declared) ? new JdbcLobLength(call, declared) : null;
    }

    public boolean sameRead(Expression expression) {
        if (!(expression instanceof MethodCallExpr earlier) || !matches(earlier)
                || LocalTypes.aliasRoot(earlier.getScope().orElseThrow()).orElse(null) != receiver
                || !Evidence.before(earlier, read)) {
            return false;
        }
        Node body = Nodes.localBindingScope(read).orElse(null);
        if (body == null || Nodes.localBindingScope(earlier).orElse(null) != body
                || earlier.findAncestor(LambdaExpr.class).orElse(null) != read.findAncestor(LambdaExpr.class).orElse(null)
                || Nodes.enclosingLoop(earlier).orElse(null) != Nodes.enclosingLoop(read).orElse(null)) {
            return false;
        }
        // Даже вызов через другую ссылку способен изменить LOB. Не переносим границу через чужой вызов.
        return body.findFirst(MethodCallExpr.class, other -> Evidence.between(earlier, other, read)
                && !matches(other)).isEmpty();
    }
}
