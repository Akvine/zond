package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.SocketException;
import java.sql.SQLException;
import java.text.ParseException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/** Для неизвестных типов проекта сохраняем неопределённость. Проверяем только доказуемые несовпадения. */
public final class MockitoAnswers {
    private static final Set<String> THROWS = Set.of("thenThrow", "willThrow", "doThrow");
    private static final Map<String, String> BOX = Map.of("int", "Integer", "long", "Long", "double", "Double",
            "float", "Float", "boolean", "Boolean", "char", "Character", "byte", "Byte", "short", "Short");
    private static final Set<String> SCALAR = Set.of("Integer", "Long", "Float", "Double", "Short", "Byte",
            "Character", "Boolean", "String");
    private static final Map<String, Class<?>> CHECKED = Map.ofEntries(
            Map.entry("Exception", Exception.class), Map.entry("Throwable", Throwable.class),
            Map.entry("IOException", IOException.class), Map.entry("EOFException", EOFException.class),
            Map.entry("FileNotFoundException", FileNotFoundException.class),
            Map.entry("UnsupportedEncodingException", UnsupportedEncodingException.class),
            Map.entry("SocketException", SocketException.class), Map.entry("InterruptedException", InterruptedException.class),
            Map.entry("SQLException", SQLException.class), Map.entry("ParseException", ParseException.class),
            Map.entry("TimeoutException", TimeoutException.class),
            Map.entry("ReflectiveOperationException", ReflectiveOperationException.class),
            Map.entry("IllegalAccessException", IllegalAccessException.class),
            Map.entry("ClassNotFoundException", ClassNotFoundException.class));

    private MockitoAnswers() {
    }

    public static boolean incompatible(MethodCallExpr answer, MethodDeclaration method) {
        String name = answer.getNameAsString();
        Type type = method.getType();
        if (name.equals("doNothing") || name.equals("willDoNothing")) {
            return !type.isVoidType() && !LocalTypes.typeName(type).equals("Void");
        }
        if (!(name.equals("doReturn") || name.equals("willReturn"))) {
            return false;
        }
        String expected = boxed(LocalTypes.typeName(type));
        for (Expression argument : answer.getArguments()) {
            Expression value = LocalTypes.initialExpression(argument);
            if (value.isNullLiteralExpr()) {
                if (type.isPrimitiveType() || type.isVoidType()) {
                    return true;
                }
                continue;
            }
            if (type.isVoidType()) {
                return true;
            }
            if (SCALAR.contains(expected) && (value.isLiteralExpr()
                    || value.isCastExpr() && value.asCastExpr().getType().isPrimitiveType()
                    || value.isUnaryExpr() && value.asUnaryExpr().getExpression().isLiteralExpr())) {
                String actual = boxed(LocalTypes.typeOf(value).orElse(""));
                if (SCALAR.contains(actual) && !actual.equals(expected)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String boxed(String type) {
        return BOX.getOrDefault(type, type);
    }

    public static boolean checked(MethodCallExpr answer, MethodDeclaration method) {
        if (!THROWS.contains(answer.getNameAsString())) {
            return false;
        }
        for (Expression argument : answer.getArguments()) {
            Expression value = LocalTypes.initialExpression(Nodes.unwrap(argument));
            Type type = value.isObjectCreationExpr() ? value.asObjectCreationExpr().getType()
                    : value.isClassExpr() ? value.asClassExpr().getType() : null;
            Class<?> exception = type == null ? null : known(type);
            if (exception != null && !allowed(exception, method)) {
                return true;
            }
        }
        return false;
    }

    private static boolean allowed(Class<?> exception, MethodDeclaration method) {
        for (Type declared : method.getThrownExceptions()) {
            Class<?> contract = known(declared);
            if (contract == null || contract.isAssignableFrom(exception)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> known(Type type) {
        Class<?> value = CHECKED.get(LocalTypes.typeName(type));
        return value != null && LibraryTypes.isType(type, value.getName()) ? value : null;
    }
}
