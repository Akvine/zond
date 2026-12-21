package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Set;

/** Доказанный успешный разбор ограничивает алфавит исходной строки только на пути успеха. */
public final class ValidatedLogText {
    private static final Set<String> INTEGER_TYPES = Set.of("Integer", "Long", "Byte", "Short");

    private ValidatedLogText() {
    }

    public static boolean singleLine(MethodCallExpr log, Expression value) {
        Statement statement = log.findAncestor(Statement.class).orElse(null);
        if (statement == null || !statement.isExpressionStmt() || statement.asExpressionStmt().getExpression() != log) {
            return false;
        }
        if (checkedByCondition(statement, value)) {
            return true;
        }
        if (!(value instanceof NameExpr name) || !local(name)) {
            return false;
        }
        Node child = statement;
        while (child.getParentNode().isPresent()) {
            Node parent = child.getParentNode().get();
            if (parent instanceof BlockStmt block) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == child) {
                        break;
                    }
                    if (successfulParse(earlier, name)) {
                        return true;
                    }
                }
            } else if (!(parent instanceof IfStmt)) {
                break;
            }
            child = parent;
        }
        return false;
    }

    private static boolean successfulParse(Statement statement, NameExpr use) {
        if (statement instanceof TryStmt attempt) {
            if (attempt.getFinallyBlock().isPresent() || !attempt.getResources().isEmpty()
                    || attempt.getTryBlock().getStatements().size() != 1
                    || attempt.getCatchClauses().stream().anyMatch(clause -> !exits(clause.getBody()))) {
                return false;
            }
            statement = attempt.getTryBlock().getStatement(0);
        }
        if (!statement.isExpressionStmt()) {
            return false;
        }
        Expression test = statement.asExpressionStmt().getExpression();
        if (test instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            test = assignment.getValue();
        }
        if (!(test instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || !(call.getArgument(0) instanceof NameExpr input) || !AssertedValues.sameValue(input, use)) {
            return false;
        }
        if (enumLookup(call)) {
            return true;
        }
        for (String type : INTEGER_TYPES) {
            String method = type.equals("Integer") ? "parseInt" : "parse" + type;
            if ((call.getNameAsString().equals(method) || call.getNameAsString().equals("valueOf"))
                    && MethodCalls.isStaticCallOn(call, "java.lang." + type)) {
                return true;
            }
        }
        return false;
    }

    private static boolean exits(BlockStmt block) {
        List<Statement> statements = block.getStatements();
        return !statements.isEmpty() && (statements.getLast().isThrowStmt() || statements.getLast().isReturnStmt());
    }

    private static boolean checkedByCondition(Statement statement, Expression value) {
        Node branch = statement;
        if (statement.getParentNode().orElse(null) instanceof BlockStmt block && block.getStatement(0) == statement) {
            branch = block;
        }
        if (!(branch.getParentNode().orElse(null) instanceof IfStmt guard)
                || !(Nodes.unwrap(guard.getCondition()) instanceof BinaryExpr comparison)
                || comparison.getOperator() != BinaryExpr.Operator.EQUALS
                && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
            return false;
        }
        if (!(comparison.getLeft() instanceof MethodCallExpr parse) || !enumLookup(parse)
                || !comparison.getRight().isFieldAccessExpr() && !comparison.getRight().isNameExpr()) {
            return false;
        }
        Expression input = parse.getArgument(0);
        if (input instanceof NameExpr original && value instanceof NameExpr name) {
            return local(name) && AssertedValues.sameValue(original, name);
        }
        if (!(input instanceof MethodCallExpr before) || !(value instanceof MethodCallExpr after)
                || !before.getNameAsString().equals(after.getNameAsString())
                || !(before.getScope().orElse(null) instanceof NameExpr first)
                || !(after.getScope().orElse(null) instanceof NameExpr second)
                || !after.getArguments().isEmpty() || !local(first) || !AssertedValues.sameValue(first, second)) {
            return false;
        }
        String property = PropertyAccess.readProperty(before).orElse(null);
        return property != null && LocalTypes.typeOf(first)
                .flatMap(type -> ProjectDeclarations.of(first).find(type, first))
                .filter(ClassOrInterfaceDeclaration.class::isInstance).map(ClassOrInterfaceDeclaration.class::cast)
                .filter(type -> DirectProperties.directGetter(type, property, before.getNameAsString())).isPresent();
    }

    private static boolean local(NameExpr name) {
        Node declaration = LocalTypes.findDeclaration(name).orElse(null);
        return declaration instanceof Parameter || declaration instanceof VariableDeclarator variable
                && variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance)
                .isPresent();
    }

    private static boolean enumLookup(MethodCallExpr call) {
        if (!call.getNameAsString().equals("valueOf") || call.getArguments().size() != 1
                || call.getScope().isEmpty() || LocalTypes.findDeclaration(call.getScope().get()).isPresent()) {
            return false;
        }
        String owner = Nodes.text(call.getScope().get());
        return ProjectDeclarations.of(call).find(owner, call).filter(EnumDeclaration.class::isInstance)
                .filter(type -> type.getMethodsByName("valueOf").isEmpty()).isPresent();
    }
}
