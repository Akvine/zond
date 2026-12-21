package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.Set;
import java.util.function.Predicate;

/** Какие значения Boolean могут дойти до конкретной распаковки. */
public final class BooleanFlow {
    private BooleanFlow() {
    }

    public static boolean nonNull(NameExpr use, Predicate<Expression> knownValue) {
        Node callable = Nodes.enclosingCallable(use).orElse(null);
        Node declaration = LocalTypes.findDeclaration(use).orElse(null);
        if (callable == null || declaration == null) {
            return false;
        }
        if (Guards.isProven(use, (check, truth) -> impliesNonNull(check, truth, use),
                call -> assertion(call, use))) {
            return true;
        }
        if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return false;
        }
        ReachingDefinitions flow = ReachingDefinitions.of(callable);
        Set<Node> definitions = flow.definitionsOf(use).orElse(Set.of());
        if (definitions.isEmpty()) {
            return false;
        }
        if (definitions.stream().allMatch(definition -> known(definition, knownValue))) {
            return true;
        }
        for (Node node = use; node != null && node != callable; node = node.getParentNode().orElse(null)) {
            if (!(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement earlier : block.getStatements()) {
                if (earlier == node) {
                    break;
                }
                if (hasDefault(earlier, declaration, flow, definitions, knownValue)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean known(Node definition, Predicate<Expression> knownValue) {
        if (definition instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return knownValue.test(Nodes.unwrap(assignment.getValue()));
        }
        return definition instanceof VariableDeclarator variable
                && variable.getInitializer().map(Nodes::unwrap).filter(knownValue).isPresent();
    }

    private static boolean hasDefault(Statement statement, Node declaration, ReachingDefinitions flow,
                                      Set<Node> definitions, Predicate<Expression> knownValue) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().stream()
                    .anyMatch(child -> hasDefault(child, declaration, flow, definitions, knownValue));
        }
        if (!(statement instanceof IfStmt branch) || branch.getElseStmt().isPresent()) {
            return false;
        }
        if (!(nullOperand(Nodes.unwrap(branch.getCondition()), true) instanceof NameExpr tested)
                || LocalTypes.findDeclaration(tested).orElse(null) != declaration) {
            return false;
        }
        Statement body = branch.getThenStmt();
        if (body instanceof BlockStmt block && block.getStatements().size() == 1) {
            body = block.getStatement(0);
        }
        if (!body.isExpressionStmt() || !(body.asExpressionStmt().getExpression() instanceof AssignExpr replacement)
                || replacement.getOperator() != AssignExpr.Operator.ASSIGN
                || LocalTypes.findDeclaration(replacement.getTarget()).orElse(null) != declaration
                || !knownValue.test(Nodes.unwrap(replacement.getValue()))) {
            return false;
        }
        // Прежние определения доходят сюда только по ветке, на которой значение уже было ненулевым.
        Set<Node> previous = flow.definitionsOf(tested).orElse(Set.of());
        return definitions.stream().anyMatch(definition -> definition == replacement)
                && definitions.stream().allMatch(definition -> definition == replacement || known(definition, knownValue)
                        || previous.stream().anyMatch(old -> old == definition));
    }

    private static boolean assertion(MethodCallExpr call, NameExpr use) {
        return nullAssertion(call) && sameValue(Nodes.unwrap(call.getArgument(0)), use);
    }

    private static boolean nullAssertion(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && switch (call.getNameAsString()) {
            case "requireNonNull" -> MethodCalls.isStaticCallOn(call, "java.util.Objects");
            case "notNull" -> MethodCalls.isStaticCallOn(call, "org.springframework.util.Assert")
                    || MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.Validate");
            case "checkNotNull" -> MethodCalls.isStaticCallOn(call, "com.google.common.base.Preconditions");
            default -> false;
        };
    }

    private static boolean impliesNonNull(Expression condition, boolean truth, NameExpr use) {
        Expression checked = nullOperand(condition, !truth);
        return checked != null && sameValue(checked, use);
    }

    private static boolean sameValue(Expression first, NameExpr second) {
        if (first instanceof NameExpr name && AssertedValues.sameValue(name, second)) {
            return true;
        }
        Node declared = LocalTypes.findDeclaration(first).orElse(null);
        Statement statement = first.findAncestor(Statement.class).orElse(null);
        return declared instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration
                && LocalTypes.findDeclaration(second).orElse(null) == declared
                && statement != null && unchangedField(statement, second, declared);
    }

    private static boolean unchangedField(Statement check, NameExpr use, Node declaration) {
        Statement read = use.findAncestor(Statement.class).orElse(null);
        if (read == null) {
            return false;
        }
        if (read != check) {
            if (!(check.getParentNode().orElse(null) instanceof BlockStmt block)
                    || read.getParentNode().orElse(null) != block) {
                return false;
            }
            boolean afterCheck = false;
            for (Statement statement : block.getStatements()) {
                if (statement == read) {
                    break;
                }
                if (afterCheck && !pureValidation(statement)) {
                    return false;
                }
                afterCheck |= statement == check;
            }
        }
        return read.findFirst(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declaration).isEmpty();
    }

    private static boolean pureValidation(Statement statement) {
        if (statement instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                && branch.getCondition().findFirst(MethodCallExpr.class).isEmpty()
                && branch.getCondition().findFirst(AssignExpr.class).isEmpty()) {
            Statement rejection = branch.getThenStmt();
            return rejection.isThrowStmt() || rejection.isBlockStmt()
                    && rejection.asBlockStmt().getStatements().size() == 1
                    && rejection.asBlockStmt().getStatement(0).isThrowStmt();
        }
        return statement.isExpressionStmt()
                && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                && nullAssertion(call) && call.findAll(MethodCallExpr.class).size() == 1
                && call.findFirst(AssignExpr.class).isEmpty();
    }

    private static Expression nullOperand(Expression condition, boolean equals) {
        if (condition instanceof BinaryExpr comparison
                && comparison.getOperator() == (equals ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            if (left.isNullLiteralExpr()) {
                return right;
            }
            if (right.isNullLiteralExpr()) {
                return left;
            }
        }
        if (condition instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getNameAsString().equals(equals ? "isNull" : "nonNull")
                && MethodCalls.isStaticCallOn(call, "java.util.Objects")) {
            return Nodes.unwrap(call.getArgument(0));
        }
        return null;
    }
}
