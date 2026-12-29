package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Set;

/** Сопоставляет прочитанные значения, включая псевдонимы, а не только написание переменных. */
public final class MapAccess {
    private static final int MAX_LINKS = 12;

    private final MethodCallExpr read;
    private final Node owner;
    private final LocalDefinitions definitions;

    public MapAccess(MethodCallExpr read) {
        this.read = read;
        this.definitions = new LocalDefinitions(read);
        this.owner = Nodes.enclosingCallable(read).orElse(null);
    }

    public boolean sameEntry(MethodCallExpr action) {
        if (read.getScope().isEmpty() || action.getScope().isEmpty()
                || read.getArguments().isEmpty() || action.getArguments().isEmpty()
                || SharedState.execution(read) != SharedState.execution(action)) {
            return false;
        }
        return same(read.getScope().orElseThrow(), action.getScope().orElseThrow())
                && same(read.getArgument(0), action.getArgument(0));
    }

    public boolean same(Expression before, Expression after) {
        return same(before, after, 0);
    }

    public boolean same(Expression before, Expression after, int depth) {
        if (depth >= MAX_LINKS) {
            return false;
        }
        Expression first = origin(before);
        Expression second = origin(after);
        if (first == second) {
            return true;
        }
        if (first.isLiteralExpr() && second.isLiteralExpr()) {
            return first.equals(second);
        }
        if (first instanceof MethodCallExpr call && second instanceof MethodCallExpr later) {
            return sameCall(call, later, depth + 1);
        }
        if (first instanceof BinaryExpr left && second instanceof BinaryExpr right) {
            return left.getOperator() == right.getOperator()
                    && same(left.getLeft(), right.getLeft(), depth + 1)
                    && same(left.getRight(), right.getRight(), depth + 1);
        }
        Node declared = LocalTypes.findDeclaration(first).orElse(null);
        if (declared != null) {
            if (declared != LocalTypes.findDeclaration(second).orElse(null)) {
                return false;
            }
            if (declared.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                return !field.isVolatile() && (field.isFinal() || unchangedField(declared, after));
            }
            if (!ConstantValues.isReassigned(declared)) {
                return true;
            }
            if (first instanceof NameExpr left && second instanceof NameExpr right && owner != null) {
                Set<Node> leftWrites = reaching(left);
                Set<Node> rightWrites = reaching(right);
                return !leftWrites.isEmpty() && leftWrites.size() == rightWrites.size()
                        && leftWrites.stream().allMatch(site -> rightWrites.stream().anyMatch(other -> other == site));
            }
            return false;
        }
        if (first instanceof NameExpr constant && second instanceof NameExpr
                && first.equals(second) && LocalTypes.findDeclaration(second).isEmpty()) {
            return Character.isUpperCase(constant.getNameAsString().charAt(0));
        }
        if (first.isFieldAccessExpr() && second.isFieldAccessExpr() && first.equals(second)) {
            return first.asFieldAccessExpr().getScope().isNameExpr()
                    && LocalTypes.findDeclaration(first.asFieldAccessExpr().getScope()).isEmpty();
        }
        return false;
    }

    public boolean sameCall(MethodCallExpr left, MethodCallExpr right, int depth) {
        if (!left.getNameAsString().equals(right.getNameAsString()) || left.getArguments().size() != right.getArguments().size()
                || left.getScope().isPresent() != right.getScope().isPresent() || !MapKeyExpressions.repeatable(left)) {
            return false;
        }
        if (left.getScope().isPresent() && !same(left.getScope().orElseThrow(), right.getScope().orElseThrow(), depth)) {
            return false;
        }
        for (int i = 0; i < left.getArguments().size(); i++) {
            if (!same(left.getArgument(i), right.getArgument(i), depth)) {
                return false;
            }
        }
        return true;
    }

    /** Переприсваивание не всегда меняет объект. Идём к правой части, только если она однозначна. */
    public Expression origin(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int step = 0; step < MAX_LINKS; step++) {
            if (!(current instanceof NameExpr name)) {
                break;
            }
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            if (declared == null || declared.getParentNode().orElse(null) instanceof FieldDeclaration) {
                break;
            }
            Node definition = declared;
            if (ConstantValues.isReassigned(declared)) {
                Set<Node> writes = reaching(name);
                if (writes.size() != 1) {
                    break;
                }
                definition = writes.iterator().next();
            }
            Expression initial = LocalDefinitions.writtenValue(definition);
            if (initial == null || !initial.isNameExpr() && !initial.isLiteralExpr()
                    && !(initial.isFieldAccessExpr() && initial.asFieldAccessExpr().getScope().isThisExpr())) {
                break;
            }
            current = initial;
        }
        return current;
    }

    public Expression source(Expression value) {
        return definitions.source(value);
    }

    public Set<Node> reaching(NameExpr expression) {
        return definitions.reaching(expression);
    }

    public boolean unchangedField(Node field, Node end) {
        if (owner == null) {
            return false;
        }
        return owner.findFirst(AssignExpr.class, assignment -> Evidence.between(read, assignment, end)
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field).isEmpty()
                && owner.findFirst(UnaryExpr.class, update -> Evidence.between(read, update, end)
                && LocalTypes.findDeclaration(update.getExpression()).orElse(null) == field
                && switch (update.getOperator()) {
                    case PREFIX_DECREMENT, PREFIX_INCREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                    default -> false;
                }).isEmpty();
    }
}
