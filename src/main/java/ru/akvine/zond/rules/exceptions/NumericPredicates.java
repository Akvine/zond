package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

/** Связывает успешный булев валидатор с повторным разбором того же текста. */
public final class NumericPredicates {
    private static final int MAX_DELEGATIONS = 4;

    private NumericPredicates() {
    }

    public static boolean validated(MethodCallExpr parse) {
        return NumberParsers.contract(parse) != null && Guards.guardedByBranch(parse, (test, truth) ->
                truth && test instanceof MethodCallExpr call && predicate(call, parse, call, null, MAX_DELEGATIONS));
    }

    public static boolean broaderFormat(MethodCallExpr parse) {
        if (parse.getArguments().size() != 1 || NumericText.safeDigits(parse) == Integer.MAX_VALUE) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(parse.getArgument(0)).orElse(null);
        return declared != null && !ConstantValues.isReassigned(declared)
                && Guards.guardedByBranch(parse, (test, truth) -> truth && test instanceof MethodCallExpr call
                && call.getNameAsString().equals("isCreatable") && call.getArguments().size() == 1
                && MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.math.NumberUtils")
                && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == declared);
    }

    private static boolean predicate(MethodCallExpr call, MethodCallExpr parse, MethodCallExpr guard,
                                     Node forwarded, int depth) {
        if (depth == 0 || call.getArguments().size() > 1 || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return false;
        }
        MethodDeclaration method = call.findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
        if (method == null || !method.isPrivate() || method.getBody().isEmpty()
                || method.getParameters().size() != call.getArguments().size() || !method.getTypeAsString().equals("boolean")) {
            return false;
        }
        Node parameter = null;
        if (!call.getArguments().isEmpty()) {
            Expression argument = Nodes.unwrap(call.getArgument(0));
            if (forwarded == null ? !sameInput(argument, parse, guard)
                    : LocalTypes.findDeclaration(argument).orElse(null) != forwarded) {
                return false;
            }
            parameter = method.getParameter(0);
            if (ConstantValues.isReassigned(parameter)) {
                return false;
            }
        }
        BlockStmt body = method.getBody().get();
        if (body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt result
                && result.getExpression().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr next) {
            return predicate(next, parse, guard, parameter, depth - 1);
        }
        return parameter != null && parsesOrRejects(body, parameter, NumberParsers.contract(parse));
    }

    public static boolean parsesOrRejects(BlockStmt body, Node parameter, NumberParsers.Contract contract) {
        if (body.isEmpty()) {
            return false;
        }
        int last = body.getStatements().size() - 1;
        for (int i = 0; i < last; i++) {
            if (!(body.getStatement(i) instanceof IfStmt choice) || choice.getElseStmt().isPresent()
                    || !rejects(choice.getThenStmt())) {
                return false;
            }
        }
        if (!(body.getStatement(last) instanceof TryStmt attempt) || !attempt.getResources().isEmpty()
                || attempt.getFinallyBlock().isPresent() || attempt.getCatchClauses().size() != 1
                || !rejects(attempt.getCatchClauses().get(0).getBody()) || attempt.getTryBlock().isEmpty()) {
            return false;
        }
        Statement first = attempt.getTryBlock().getStatement(0);
        return first.findFirst(MethodCallExpr.class, call -> !Nodes.isInNestedScope(call, first)
                && !Branches.isConditionalWithin(call, first) && NumberParsers.matches(call)
                && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == parameter
                && contract.equals(NumberParsers.contract(call))).isPresent();
    }

    private static boolean rejects(Statement statement) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            statement = block.getStatement(0);
        }
        return statement instanceof ReturnStmt result && result.getExpression()
                .filter(Expression::isBooleanLiteralExpr).filter(value -> !value.asBooleanLiteralExpr().getValue()).isPresent();
    }

    private static boolean sameInput(Expression value, MethodCallExpr parse, MethodCallExpr guard) {
        Expression parsed = Nodes.unwrap(parse.getArgument(0));
        Node input = LocalTypes.findDeclaration(value).orElse(null);
        if (input != null && input == LocalTypes.findDeclaration(parsed).orElse(null)) {
            return !(input.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal())
                    && !ConstantValues.isReassigned(input);
        }
        if (!(value instanceof MethodCallExpr checked) || !(parsed instanceof MethodCallExpr used)
                || !textFieldRead(checked) || !textFieldRead(used) || Nodes.enclosingLoop(parse).isPresent()) {
            return false;
        }
        Node control = checked.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        return control instanceof VariableDeclarator variable
                && used.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isPrivate()
                && unchanged(variable, guard, parse);
    }

    public static boolean textFieldRead(MethodCallExpr call) {
        if (!call.getNameAsString().equals("getValue") || !call.getArguments().isEmpty()
                || !(call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator control)) {
            return false;
        }
        return LibraryTypes.isType(control.getType(), "com.vaadin.flow.component.textfield.TextField")
                || LibraryTypes.isType(control.getType(), "io.jmix.ui.component.TextField")
                && LibraryTypes.argument(control.getType(), 0).filter(type -> LocalTypes.typeName(type).equals("String")).isPresent();
    }

    private static boolean unchanged(VariableDeclarator field, MethodCallExpr guard, MethodCallExpr parse) {
        MethodDeclaration owner = parse.findAncestor(MethodDeclaration.class).orElse(null);
        if (owner == null || Nodes.isInNestedScope(parse, owner)) {
            return false;
        }
        return owner.findFirst(Node.class, node -> Evidence.before(guard, node) && Evidence.before(node, parse)
                && (node instanceof MethodCallExpr call && call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()
                || node instanceof Expression reference && (reference.isNameExpr() || reference.isFieldAccessExpr())
                && LocalTypes.findDeclaration(reference).orElse(null) == field)).isEmpty();
    }
}
