package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ResultSetReaders;
import ru.akvine.zond.rules.support.Review;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** В RowMapper и RowCallbackHandler курсор уже установлен на обрабатываемую строку. */
public final class SpringRowCursor {
    private static final String MAPPER = "org.springframework.jdbc.core.RowMapper";
    private static final String HANDLER = "org.springframework.jdbc.core.RowCallbackHandler";

    private final Review scan;
    private final Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());

    private SpringRowCursor(Review scan) {
        this.scan = scan;
    }

    public static void inspect(Review scan) {
        SpringRowCursor callbacks = new SpringRowCursor(scan);
        scan.methods().filter(callbacks::implementation).forEach(callbacks::inspectMethod);
        scan.calls("query", "queryForObject", "queryForStream")
                .filter(call -> call.getArguments().size() > 1)
                .filter(call -> call.getScope().filter(JdbcBatches::hasSpringContract).isPresent())
                .forEach(callbacks::query);
    }

    private boolean implementation(MethodDeclaration method) {
        String name = method.getNameAsString();
        String contract;
        if (name.equals("mapRow") && method.getParameters().size() == 2) {
            contract = MAPPER;
        } else if (name.equals("processRow") && method.getParameters().size() == 1) {
            contract = HANDLER;
        } else {
            return false;
        }
        Node parent = method.getParentNode().orElse(null);
        if (parent instanceof ObjectCreationExpr anonymous) {
            return LibraryTypes.isType(anonymous.getType(), contract);
        }
        return parent instanceof ClassOrInterfaceDeclaration type
                && type.getImplementedTypes().stream().anyMatch(usage -> LibraryTypes.isType(usage, contract));
    }

    private void inspectMethod(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getParameters().isEmpty()) {
            return;
        }
        Parameter cursor = method.getParameter(0);
        if (LibraryTypes.isType(cursor.getType(), "java.sql.ResultSet")) {
            inspectBody(cursor, method);
        }
    }

    private void query(MethodCallExpr query) {
        for (int i = 1; i < query.getArguments().size(); i++) {
            Expression argument = Nodes.unwrap(query.getArgument(i));
            Expression callback = ResultSetReaders.source(argument).orElse(argument);
            if (callback instanceof LambdaExpr lambda && !lambda.getParameters().isEmpty()) {
                if (lambda.getParameters().size() == 2
                        || lambda.getParameters().size() == 1 && rowCallback(argument, lambda, query)) {
                    inspectBody(lambda.getParameter(0), lambda);
                }
            } else if (callback instanceof MethodReferenceExpr reference) {
                List<MethodDeclaration> targets = MethodReferences.targets(reference, scan.classes());
                if (targets.size() == 1) {
                    MethodDeclaration method = targets.getFirst();
                    if (method.getParameters().size() == 2
                            || method.getParameters().size() == 1 && method.getType().isVoidType()) {
                        inspectMethod(method);
                    }
                }
            }
        }
    }

    private static boolean rowCallback(Expression argument, LambdaExpr lambda, MethodCallExpr query) {
        if (!query.getNameAsString().equals("query")) {
            return false;
        }
        if (argument != lambda) {
            return LibraryTypes.isType(argument, HANDLER);
        }
        // ResultSetExtractor сам обходит строки и возвращает общий результат.
        if (!lambda.getBody().isBlockStmt()) {
            return false;
        }
        return lambda.getBody().findFirst(ReturnStmt.class, statement -> statement.getExpression().isPresent()
                && !Nodes.isInNestedScope(statement, lambda)).isEmpty();
    }

    private void inspectBody(Parameter cursor, Node body) {
        if (!visited.add(cursor)) {
            return;
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (CursorPosition.moves(call) && !Nodes.isInNestedScope(call, body)
                    && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == cursor
                    && !ConstantValues.isUnreachable(call, body)) {
                scan.report(call.getName(), "Курсор передвигает Spring JDBC. Вызов " + call.getNameAsString()
                        + "() в обработчике одной строки может пропустить данные. "
                        + "Для самостоятельного обхода используйте ResultSetExtractor.");
            }
        }
    }
}
