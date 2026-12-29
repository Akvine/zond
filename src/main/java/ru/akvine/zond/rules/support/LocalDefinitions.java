package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Присваивания, определяющие значение ссылки в точке чтения. Один обход на метод при первом изменении. */
public final class LocalDefinitions {
    private static final int MAX_ALTERNATIVES = 12;

    private final Node owner;
    private final ArgumentFacts arguments;
    private ReachingDefinitions definitions;

    public LocalDefinitions(Node usage) {
        this(usage, null);
    }

    public LocalDefinitions(Node usage, ArgumentFacts arguments) {
        this.arguments = arguments;
        this.owner = usage instanceof CallableDeclaration<?> ? usage : Nodes.enclosingCallable(usage).orElse(null);
    }

    public Set<Node> reaching(NameExpr expression) {
        if (owner == null || !Nodes.isInside(expression, owner)) {
            return Set.of();
        }
        if (definitions == null) {
            definitions = ReachingDefinitions.forValueReads(owner, arguments);
        }
        return definitions.definitionsOf(expression).orElse(Set.of());
    }

    /** Однозначное значение в точке чтения, в том числе при раздельном объявлении и присваивании. */
    public Expression source(Expression input) {
        Expression current = Nodes.unwrap(input);
        for (int step = 0; step < MAX_ALTERNATIVES && current instanceof NameExpr name; step++) {
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            if (declared == null || declared.getParentNode().orElse(null) instanceof FieldDeclaration) {
                break;
            }
            List<Expression> choices = alternatives(current);
            if (choices.size() != 1) {
                break;
            }
            current = Nodes.unwrap(choices.getFirst());
        }
        return current;
    }

    /** Пустой результат означает, что хотя бы одна из альтернатив неизвестна. */
    public List<Expression> alternatives(Expression input) {
        Expression current = Nodes.unwrap(input);
        if (current.isConditionalExpr()) {
            return List.of(current.asConditionalExpr().getThenExpr(), current.asConditionalExpr().getElseExpr());
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(null);
        if (declared == null) {
            return List.of();
        }
        if (declared.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isFinal() ? initial(declared) : List.of();
        }
        if (!ConstantValues.isReassigned(declared)) {
            return initial(declared);
        }
        if (!(current instanceof NameExpr name)) {
            return List.of();
        }
        Set<Node> writes = reaching(name);
        if (writes.isEmpty() || writes.size() > MAX_ALTERNATIVES) {
            return List.of();
        }
        List<Expression> choices = new ArrayList<>(writes.size());
        for (Node write : writes) {
            Expression value = writtenValue(write);
            if (value == null || write != declared && !sameTarget(write, declared)) {
                return List.of();
            }
            choices.add(value);
        }
        return choices;
    }

    public static boolean sameTarget(Node write, Node declared) {
        return write instanceof AssignExpr assignment
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declared;
    }

    public static List<Expression> initial(Node declaration) {
        Expression value = writtenValue(declaration);
        return value == null ? List.of() : List.of(value);
    }

    public static Expression writtenValue(Node definition) {
        if (definition instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return Nodes.unwrap(assignment.getValue());
        }
        if (definition instanceof VariableDeclarator variable) {
            return variable.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        return null;
    }
}
