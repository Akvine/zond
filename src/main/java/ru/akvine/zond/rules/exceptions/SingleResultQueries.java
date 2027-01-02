package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;

import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class SingleResultQueries {
    private static final Set<String> FACTORIES = Set.of("createQuery", "createNativeQuery");
    private static final Set<String> SEQUENCES = Set.of("nextvaluesql", "nextvalsql", "nextvaluequery", "nextvalquery");
    private static final Set<String> IDENTIFIER_PARTS = Set.of("schema", "schemaname", "table", "tablename", "catalog", "catalogname");
    private static final int MAX_STEPS = 16;

    private SingleResultQueries() {
    }

    public static boolean returnsRow(MethodCallExpr call, List<SourceFile> files) {
        Expression argument = argument(call);
        if (argument == null) {
            return false;
        }
        if (CriteriaProjections.aggregate(argument, call)) {
            return true;
        }
        QueryFragments alternatives = new QueryVariants(SingleResultQueries::identifier).alternatives(argument);
        if (alternatives.complete()) {
            List<String> queries = alternatives.texts();
            return !queries.isEmpty() && (!alternatives.symbolic() || alternatives.plan().expand().exhaustive())
                    && queries.stream().allMatch(SingleRowSql::returnsRow);
        }
        return builtInOperation(argument) || new SingleRowInputs(argument, files).returnsRow(argument)
                || ConstructorQueries.returnsRow(argument, files);
    }

    private static Expression argument(MethodCallExpr call) {
        if (call.getNameAsString().equals("queryForObject")) {
            return Nodes.unwrap(call.getArgument(0));
        }
        Expression current = call.getScope().orElse(null);
        for (int step = 0; current != null && step < MAX_STEPS; step++) {
            current = Nodes.unwrap(current);
            if (current instanceof MethodCallExpr invocation) {
                String name = invocation.getNameAsString();
                if (FACTORIES.contains(name) && !invocation.getArguments().isEmpty()) {
                    return Nodes.unwrap(invocation.getArgument(0));
                }
                if (!name.startsWith("set") || name.equals("setFirstResult") || name.equals("setMaxResults")) {
                    return null;
                }
                current = invocation.getScope().orElse(null);
            } else if (current instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null)
                    instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
                if (CriteriaProjections.paged(name, call)) {
                    return null;
                }
                current = variable.getInitializer().orElse(null);
            } else {
                return null;
            }
        }
        return null;
    }

    private static boolean builtInOperation(Expression argument) {
        Expression expression = argument;
        if (argument instanceof NameExpr name) {
            if (LocalTypes.findDeclaration(name).isEmpty()) {
                return SEQUENCES.contains(name.getNameAsString().toLowerCase(Locale.ROOT));
            }
            if (!(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)
                    || ConstantValues.isReassigned(local)) {
                return false;
            }
            expression = local.getInitializer().orElse(null);
        }
        if (!(expression instanceof MethodCallExpr call)) {
            return false;
        }
        return SingleRowBuilder.returnsRow(call);
    }

    // Неизвестные фрагменты SQL не подставляем. Исключение — простой составитель имени таблицы,
    // в котором проверены все return, включая ветви разных диалектов.
    private static QueryFragments identifier(Expression expression) {
        if (!(expression instanceof MethodCallExpr call)) {
            return QueryFragments.UNKNOWN;
        }
        TypeDeclaration<?> owner;
        if (call.getScope().isEmpty()) {
            owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        } else if (call.getScope().get() instanceof NameExpr name && LocalTypes.findDeclaration(name).isEmpty()) {
            owner = ProjectDeclarations.of(call).find(name.getNameAsString(), call).orElse(null);
        } else {
            return QueryFragments.UNKNOWN;
        }
        if (owner == null) {
            return QueryFragments.UNKNOWN;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
        if (method == null || !method.isStatic() || !LocalTypes.typeName(method.getType()).equals("String")
                || method.getParameters().stream().anyMatch(ConstantValues::isReassigned)) {
            return QueryFragments.UNKNOWN;
        }
        List<ReturnStmt> results = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        if (results.isEmpty() || results.stream().anyMatch(result -> result.getExpression()
                .filter(value -> identifierPart(value, 0)).isEmpty())) {
            return QueryFragments.UNKNOWN;
        }
        return QueryFragments.text("dynamic_table");
    }

    private static boolean identifierPart(Expression expression, int depth) {
        if (depth > MAX_STEPS) {
            return false;
        }
        Expression part = Nodes.unwrap(expression);
        if (part instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return identifierPart(binary.getLeft(), depth + 1) && identifierPart(binary.getRight(), depth + 1);
        }
        if (part instanceof ConditionalExpr choice) {
            return identifierPart(choice.getThenExpr(), depth + 1) && identifierPart(choice.getElseExpr(), depth + 1);
        }
        if (part instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter) {
            return IDENTIFIER_PARTS.contains(parameter.getNameAsString().toLowerCase(Locale.ROOT))
                    && LocalTypes.typeName(parameter.getType()).equals("String");
        }
        if (part.isFieldAccessExpr() && part.toString().equals("StringUtils.EMPTY")) {
            return true;
        }
        String delimiters = ".[]`\"";
        if (part.isCharLiteralExpr()) {
            return delimiters.indexOf(part.asCharLiteralExpr().asChar()) >= 0;
        }
        return part.isStringLiteralExpr() && part.asStringLiteralExpr().asString().chars()
                .allMatch(ch -> delimiters.indexOf(ch) >= 0);
    }
}
