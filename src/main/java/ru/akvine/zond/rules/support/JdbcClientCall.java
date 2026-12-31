package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** От операции исполнения к sql(...). query(RowMapper) ещё не выполняет запрос, query(ResultSetExtractor) уже выполняет. */
public record JdbcClientCall(MethodCallExpr sql, MethodCallExpr query, List<MethodCallExpr> bindings) {
    private static final String CLIENT = "org.springframework.jdbc.core.simple.JdbcClient";
    private static final String JDBC = "org.springframework.jdbc.core.";
    private static final Set<String> SETTINGS = Set.of("param", "params", "paramSource", "withKeyColumns",
            "withGeneratedKeys", "withFetchSize", "withMaxRows", "withQueryTimeout");
    private static final Set<String> MAPPED = Set.of("list", "set", "single", "optional", "stream");
    private static final Set<String> RAW = Set.of("rowSet", "listOfRows", "singleRow", "singleColumn", "singleValue", "optionalValue");
    private static final Set<String> MATERIALIZED = Set.of("list", "set", "listOfRows", "singleColumn");
    private static final int MAX_LINKS = 24;

    public static boolean result(String name) {
        return MAPPED.contains(name) || RAW.contains(name);
    }

    public static boolean materialized(String name) {
        return MATERIALIZED.contains(name);
    }

    public static boolean affectsRows(String name) {
        return name.startsWith("param") || name.equals("withMaxRows");
    }

    public static boolean step(String name) {
        return SETTINGS.contains(name) || name.equals("query");
    }

    public static JdbcClientCall of(MethodCallExpr terminal) {
        return of(terminal, LocalTypes::initialExpression);
    }

    public static JdbcClientCall of(MethodCallExpr terminal, UnaryOperator<Expression> source) {
        if (terminal.getScope().isEmpty()) {
            return null;
        }
        String method = terminal.getNameAsString();
        boolean finish = result(method);
        boolean query = method.equals("query");
        if (finish ? !terminal.getArguments().isEmpty() : !query && !method.equals("update")) {
            return null;
        }
        Expression scope = Nodes.unwrap(terminal.getScope().orElseThrow());
        if (!possible(scope, finish)) {
            return null;
        }
        Expression current = source.apply(scope);
        MethodCallExpr mapping = null;
        if (finish) {
            if (!(current instanceof MethodCallExpr select) || !select.getNameAsString().equals("query")
                    || select.getScope().isEmpty() || select.getArguments().size() != (RAW.contains(method) ? 0 : 1)) {
                return specification(scope, RAW.contains(method) ? "ResultQuerySpec" : "MappedQuerySpec")
                        ? new JdbcClientCall(null, null, List.of()) : null;
            }
            mapping = select;
            current = source.apply(select.getScope().get());
        } else if (query && !immediate(terminal)) {
            return null;
        }
        List<MethodCallExpr> bindings = null;
        for (int step = 0; step < MAX_LINKS && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if (name.equals("sql") && call.getArguments().size() == 1 && call.getScope().filter(JdbcClientCall::client).isPresent()) {
                return new JdbcClientCall(call, mapping, bindings == null ? List.of() : List.copyOf(bindings));
            }
            if (!SETTINGS.contains(name) || call.getScope().isEmpty()) {
                break;
            }
            if (affectsRows(name)) {
                if (bindings == null) {
                    bindings = new ArrayList<>();
                }
                bindings.add(call);
            }
            current = source.apply(call.getScope().get());
        }
        return specification(current, "StatementSpec") ? new JdbcClientCall(null, mapping, List.of()) : null;
    }

    /** Не разворачиваем каждый stream() приложения в поисках источника данных. */
    public static boolean possible(Expression scope, boolean finish) {
        if (scope instanceof MethodCallExpr call) {
            return finish ? call.getNameAsString().equals("query") : call.getNameAsString().equals("sql")
                    || SETTINGS.contains(call.getNameAsString());
        }
        Type type = LibraryTypes.declared(scope).orElse(null);
        if (type == null) {
            return scope.isCastExpr();
        }
        if (type.isVarType()) {
            return true;
        }
        String name = LocalTypes.typeName(type);
        return finish ? name.equals("MappedQuerySpec") || name.equals("ResultQuerySpec") : name.equals("StatementSpec");
    }

    public static boolean client(Expression receiver) {
        Expression value = Nodes.unwrap(receiver);
        if (value instanceof MethodCallExpr factory && factory.getNameAsString().equals("create")
                && LibrarySymbols.on(factory, CLIENT)) {
            return true;
        }
        return LocalTypes.typeOf(value).filter("JdbcClient"::equals).isPresent()
                && LibraryTypes.compatible(value, "JdbcClient", CLIENT);
    }

    public static boolean specification(Expression value, String expected) {
        Type type = value.isCastExpr() ? value.asCastExpr().getType() : LibraryTypes.declared(value).orElse(null);
        if (type == null || !type.isClassOrInterfaceType() || !LocalTypes.typeName(type).equals(expected)) {
            return false;
        }
        String written = type.asClassOrInterfaceType().getNameWithScope();
        if (written.equals("JdbcClient." + expected)) {
            return LibraryTypes.compatible(type.asClassOrInterfaceType().getScope().orElseThrow(), CLIENT);
        }
        return written.equals(CLIENT + "." + expected) || LibraryTypes.isType(type, CLIENT + "." + expected);
    }

    public static boolean immediate(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression action = Nodes.unwrap(call.getArgument(0));
        if (action.isLambdaExpr()) {
            return action.asLambdaExpr().getParameters().size() == 1;
        }
        if (action instanceof MethodReferenceExpr reference && reference.getScope().isThisExpr()
                && Nodes.enclosingCallable(reference).flatMap(method -> method.getParentNode()).orElse(null)
                instanceof TypeDeclaration<?> owner) {
            List<MethodDeclaration> targets = MethodReferences.declarations(reference, owner);
            return targets.size() == 1 && targets.getFirst().getParameters().size() == 1;
        }
        String type = LocalTypes.typeOf(action).orElse("");
        return (type.equals("RowCallbackHandler") || type.equals("ResultSetExtractor"))
                && LibraryTypes.compatible(action, type, JDBC + type)
                || Types.isKindOf(action, Set.of(JDBC + "RowCallbackHandler", JDBC + "ResultSetExtractor")).orElse(false);
    }
}
