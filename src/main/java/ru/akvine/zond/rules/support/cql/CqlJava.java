package ru.akvine.zond.rules.support.cql;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/** Текст запроса извлекается только для API Cassandra. Одноимённые вызовы JDBC и JPA здесь не обрабатываются. */
public final class CqlJava {
    private static final String DRIVER = "com.datastax.oss.driver.api.core.";
    private static final String LEGACY = "com.datastax.driver.core.";
    private static final String SPRING = "org.springframework.data.cassandra.";
    private static final Set<String> DRIVER_METHODS = Set.of("execute", "executeAsync", "prepare", "prepareAsync",
            "executeReactive");
    private static final Set<String> SPRING_METHODS = Set.of("execute", "query", "queryForList", "queryForObject",
            "queryForMap", "queryForResultSet", "queryForStream", "select", "selectOne", "stream", "slice");
    private static final Set<String> SPRING_TYPES = Set.of("CassandraTemplate", "CassandraOperations",
            "AsyncCassandraTemplate", "AsyncCassandraOperations", "ReactiveCassandraTemplate",
            "ReactiveCassandraOperations", "CqlTemplate", "CqlOperations", "AsyncCqlTemplate", "AsyncCqlOperations",
            "ReactiveCqlTemplate", "ReactiveCqlOperations");
    private final TypeImports imports;
    private final Set<String> localNames = new HashSet<>();

    private CqlJava(SourceFile source) {
        this.imports = TypeImports.of(source.unit());
        for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
            localNames.add(type.getNameAsString());
        }
    }

    public static void inspect(SourceFile source, BiConsumer<Node, String> consumer) {
        if (source.unit().getImports().stream().noneMatch(entry -> relevant(entry.getNameAsString()))
                && source.nodesOf(AnnotationExpr.class).stream().noneMatch(item -> relevant(item.getNameAsString()))
                && source.nodesOf(ClassOrInterfaceType.class).stream().noneMatch(type ->
                type.getScope().isPresent() && relevant(type.getNameWithScope()))) {
            return;
        }
        CqlJava cql = new CqlJava(source);
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            if (cql.matches(annotation.getNameAsString(), SPRING + "repository.Query")) {
                for (Expression value : AnnotationValues.expressions(annotation, Set.of("value"))) {
                    QueryTexts.constant(value).ifPresent(text -> consumer.accept(value, text));
                }
            }
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty() || call.getScope().isEmpty() || !cql.statementCall(call)) {
                continue;
            }
            Expression query = cql.statement(call.getArgument(0));
            QueryTexts.constant(query).ifPresent(text -> consumer.accept(call.getName(), text));
        }
    }

    private static boolean relevant(String imported) {
        return imported.startsWith(DRIVER) || imported.startsWith(LEGACY) || imported.startsWith(SPRING)
                || imported.equals(DRIVER.substring(0, DRIVER.length() - 1))
                || imported.equals(LEGACY.substring(0, LEGACY.length() - 1));
    }

    private boolean statementCall(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!SPRING_METHODS.contains(name) && !DRIVER_METHODS.contains(name)) {
            return false;
        }
        Expression scope = call.getScope().orElseThrow();
        if (scope instanceof MethodCallExpr get && get.getNameAsString().equals("getCqlOperations")
                && get.getScope().isPresent()) {
            return spring(get.getScope().get()) && SPRING_METHODS.contains(name);
        }
        String type = writtenType(scope);
        if (DRIVER_METHODS.contains(name) && (matches(type, DRIVER + "CqlSession") || matches(type, LEGACY + "Session"))) {
            return true;
        }
        return SPRING_METHODS.contains(name) && spring(scope);
    }

    private boolean spring(Expression scope) {
        String written = writtenType(scope);
        String simple = written.substring(written.lastIndexOf('.') + 1);
        return SPRING_TYPES.contains(simple) && (matches(written, SPRING + "core." + simple)
                || matches(written, SPRING + "core.cql." + simple));
    }

    private static String writtenType(Expression scope) {
        Node node = LocalTypes.findDeclaration(scope).orElse(null);
        if (node instanceof Parameter parameter && parameter.getType().isClassOrInterfaceType()) {
            return parameter.getType().asClassOrInterfaceType().getNameWithScope();
        }
        if (node instanceof VariableDeclarator local && local.getType().isClassOrInterfaceType()) {
            return local.getType().asClassOrInterfaceType().getNameWithScope();
        }
        return LocalTypes.typeOf(scope).orElse("");
    }

    private Expression statement(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof MethodCallExpr build && build.getNameAsString().equals("build")
                && build.getScope().isPresent()) {
            value = build.getScope().get();
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent() && !call.getArguments().isEmpty()
                && (call.getNameAsString().equals("newInstance") || call.getNameAsString().equals("builder"))
                && matches(Nodes.text(call.getScope().get()), DRIVER + "cql.SimpleStatement")) {
            return call.getArgument(0);
        }
        if (value instanceof ObjectCreationExpr creation && !creation.getArguments().isEmpty()
                && matches(creation.getType().getNameWithScope(), LEGACY + "SimpleStatement")) {
            return creation.getArgument(0);
        }
        return expression;
    }

    private boolean matches(String written, String qualified) {
        if (written.contains(".")) {
            return written.equals(qualified);
        }
        if (localNames.contains(written) || !qualified.endsWith("." + written)) {
            return false;
        }
        if (imports.explicit().contains(qualified)) {
            return true;
        }
        return imports.wildcards().contains(qualified.substring(0, qualified.lastIndexOf('.')))
                && imports.explicit().stream().noneMatch(type -> type.endsWith("." + written));
    }
}
