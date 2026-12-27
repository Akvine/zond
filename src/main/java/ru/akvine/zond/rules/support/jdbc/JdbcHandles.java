package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Реальный вид JDBC-объекта с учётом присваивания PreparedStatement переменной типа Statement. */
public final class JdbcHandles {
    private static final Set<String> PREPARED = Set.of("PreparedStatement", "CallableStatement");
    private static final Set<String> FACTORIES = Set.of("createStatement", "prepareStatement", "prepareCall");

    public enum Kind {
        STATEMENT, PREPARED, OTHER
    }

    private JdbcHandles() {
    }

    public static boolean connection(Expression scope) {
        Expression receiver = Nodes.unwrap(scope);
        if (receiver instanceof MethodCallExpr call) {
            return call.getNameAsString().equals("getConnection") && call.getScope()
                    .filter(source -> LibraryTypes.isType(source, "javax.sql.DataSource")
                            || source.toString().equals("java.sql.DriverManager")
                            || source.toString().equals("DriverManager")
                            && LibraryTypes.imported(source, "java.sql.DriverManager", "DriverManager")).isPresent();
        }
        return LibraryTypes.isType(receiver, "java.sql.Connection");
    }

    public static boolean factory(MethodCallExpr call) {
        return FACTORIES.contains(call.getNameAsString()) && call.getScope().filter(JdbcHandles::connection).isPresent();
    }

    public static Kind kind(MethodCallExpr operation, JdbcReceivers.Scope handles) {
        if (operation.getScope().isEmpty()) {
            return Kind.OTHER;
        }
        Expression scope = Nodes.unwrap(operation.getScope().orElseThrow());
        String type = LocalTypes.typeOf(scope).orElse("");
        if (PREPARED.contains(type) && LibraryTypes.isType(scope, "java.sql." + type)) {
            return Kind.PREPARED;
        }
        boolean statement = type.equals("Statement") && LibraryTypes.isType(scope, "java.sql.Statement");
        if (!statement && !(scope instanceof MethodCallExpr) && !type.isEmpty() && !type.equals("var")) {
            return PreparedDelegation.implementsPrepared(scope) ? Kind.PREPARED : Kind.OTHER;
        }
        Node origin = handles.origin(scope);
        Expression source = JdbcReceivers.valueOf(origin);
        if (source instanceof MethodCallExpr creator && factory(creator)) {
            return creator.getNameAsString().equals("createStatement") ? Kind.STATEMENT : Kind.PREPARED;
        }
        if (source != null && PreparedDelegation.implementsPrepared(source)) {
            return Kind.PREPARED;
        }
        if (origin != null && LocalTypes.declaredType(origin).filter(PREPARED::contains).isPresent()
                && (origin instanceof VariableDeclarator variable
                        && LibraryTypes.isType(variable.getType(), "java.sql." + LocalTypes.typeName(variable.getType()))
                || origin instanceof Parameter parameter
                        && LibraryTypes.isType(parameter.getType(), "java.sql." + LocalTypes.typeName(parameter.getType())))) {
            return Kind.PREPARED;
        }
        return statement ? Kind.STATEMENT : Kind.OTHER;
    }

    public static boolean cursor(MethodCallExpr execution, JdbcReceivers.Scope handles) {
        String operation = execution.getNameAsString();
        if (!operation.equals("executeQuery") && !operation.equals("getGeneratedKeys") && !operation.equals("getResultSet")) {
            return false;
        }
        Kind kind = kind(execution, handles);
        if (kind == Kind.OTHER) {
            return false;
        }
        return !operation.equals("executeQuery") || execution.getArguments().isEmpty() == (kind == Kind.PREPARED);
    }
}
