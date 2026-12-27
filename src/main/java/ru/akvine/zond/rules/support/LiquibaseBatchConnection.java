package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.List;
import java.util.Optional;

/** Прослеживает соединение JDBC до Database из CustomTaskChange.execute по всем входящим вызовам. */
public final class LiquibaseBatchConnection {
    private static final String JDBC = "org.springframework.jdbc.";
    private final CallGraph graph;
    private int remaining = 64;

    public enum Origin {
        TEMPLATE, DATA_SOURCE, CONNECTION, LIQUIBASE_CONNECTION, DATABASE
    }

    private LiquibaseBatchConnection(CallGraph graph) {
        this.graph = graph;
    }

    public static Optional<String> task(MethodCallExpr batch, CallGraph graph) {
        if (!JdbcBatches.isBatchUpdate(batch)) {
            return Optional.empty();
        }
        LiquibaseBatchConnection trace = new LiquibaseBatchConnection(graph);
        return batch.getScope().flatMap(scope -> trace.find(scope, Origin.TEMPLATE));
    }

    private Optional<String> find(Expression expression, Origin origin) {
        if (--remaining < 0) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isCastExpr()) {
            return find(value.asCastExpr().getExpression(), origin);
        }
        if (value instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
            return constructor(object, origin);
        }
        if (value instanceof MethodCallExpr call) {
            return method(call, origin);
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof VariableDeclarator local && local.getInitializer().isPresent()
                && ConstantDeclarations.stable(local)) {
            return find(local.getInitializer().get(), origin);
        }
        if (declared instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration enclosing) {
            return argument(enclosing, parameter, origin);
        }
        return Optional.empty();
    }

    private Optional<String> constructor(ObjectCreationExpr object, Origin origin) {
        if (object.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression first = object.getArgument(0);
        if (origin == Origin.TEMPLATE && LibraryTypes.isType(object.getType(), JDBC + "core.JdbcTemplate")) {
            return find(first, Origin.DATA_SOURCE);
        }
        if (origin == Origin.TEMPLATE
                && LibraryTypes.isType(object.getType(), JDBC + "core.namedparam.NamedParameterJdbcTemplate")) {
            return find(first, Origin.DATA_SOURCE).or(() -> find(first, Origin.TEMPLATE));
        }
        if (origin == Origin.DATA_SOURCE && LibraryTypes.isType(object.getType(),
                JDBC + "datasource.SingleConnectionDataSource")) {
            return find(first, Origin.CONNECTION);
        }
        return Optional.empty();
    }

    private Optional<String> method(MethodCallExpr call, Origin origin) {
        if (call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression scope = call.getScope().get();
            if (origin == Origin.CONNECTION && call.getNameAsString().equals("getUnderlyingConnection")) {
                return find(scope, Origin.LIQUIBASE_CONNECTION);
            }
            if (origin == Origin.LIQUIBASE_CONNECTION && call.getNameAsString().equals("getConnection")) {
                return find(scope, Origin.DATABASE);
            }
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || !targets.getFirst().isPrivate()) {
            return Optional.empty();
        }
        MethodDeclaration factory = targets.getFirst();
        List<ReturnStmt> returns = factory.findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == factory && !Nodes.isInNestedScope(statement, factory));
        return returns.size() == 1 ? returns.getFirst().getExpression().flatMap(value -> find(value, origin))
                : Optional.empty();
    }

    private Optional<String> argument(MethodDeclaration method, Parameter parameter, Origin origin) {
        if (origin == Origin.DATABASE && method.isPublic() && method.getNameAsString().equals("execute")
                && method.getParameters().size() == 1 && LibraryTypes.isType(parameter.getType(), "liquibase.database.Database")
                && method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type
                && type.getImplementedTypes().stream().anyMatch(contract ->
                LibraryTypes.isType(contract, "liquibase.change.custom.CustomTaskChange"))) {
            return type.getFullyQualifiedName();
        }
        if (!method.isPrivate()) {
            return Optional.empty();
        }
        int index = method.getParameters().indexOf(parameter);
        if (index < 0 || parameter.isVarArgs()) {
            return Optional.empty();
        }
        String owner = null;
        for (CallGraph.Call link : graph.callsTo(method)) {
            if (link.site().getArguments().size() <= index || graph.targetsOf(link.site()).size() != 1) {
                return Optional.empty();
            }
            Optional<String> source = find(link.site().getArgument(index), origin);
            if (source.isEmpty() || owner != null && !owner.equals(source.get())) {
                return Optional.empty();
            }
            owner = source.get();
        }
        return Optional.ofNullable(owner);
    }
}
