package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связь между пойманным объектом и новой обёрткой после нормального выхода из конструктора. */
public final class ExceptionConstructors {
    public enum Link {
        LOST, RETAINED, UNKNOWN;

        public Link union(Link other) {
            if (this == RETAINED || other == RETAINED) {
                return RETAINED;
            }
            return this == UNKNOWN || other == UNKNOWN ? UNKNOWN : LOST;
        }
    }

    private static final Set<String> TEXT = Set.of("getMessage", "getLocalizedMessage", "toString");
    private static final int MAX_CONSTRUCTORS = 32;
    private static final int MAX_EXPRESSIONS = 128;
    private static final int MAX_DEPTH = 12;
    private int constructors;
    private int expressions;

    public boolean discards(ObjectCreationExpr creation, List<ExceptionCauses.Value> values) {
        if (creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        TypeDeclaration<?> type = declaration(creation.getType());
        if (type == null) {
            return false;
        }
        List<Link> arguments = values.stream().map(value -> value.saved() ? Link.RETAINED : Link.LOST).toList();
        return invoke(type, creation.getArguments(), arguments, MAX_DEPTH) == Link.LOST;
    }

    private Link invoke(TypeDeclaration<?> owner, List<Expression> args, List<Link> values, int depth) {
        if (depth <= 0 || ++constructors > MAX_CONSTRUCTORS) {
            return Link.UNKNOWN;
        }
        ConstructorDeclaration constructor = ConstructorSelection.choose(owner.getConstructors(), args).orElse(null);
        if (constructor == null || constructor.getParameters().size() != values.size()) {
            return Link.UNKNOWN;
        }
        Map<String, Link> names = new HashMap<>();
        for (int i = 0; i < values.size(); i++) {
            names.put(constructor.getParameter(i).getNameAsString(), values.get(i));
        }
        Link result = Link.LOST;
        for (Statement statement : constructor.getBody().getStatements()) {
            if (statement.isEmptyStmt()) {
                continue;
            }
            if (statement instanceof ExplicitConstructorInvocationStmt next) {
                TypeDeclaration<?> target = next.isThis() ? owner : parent(owner);
                result = result.union(forward(target, next.getArguments(), names, depth - 1));
            } else if (statement.isExpressionStmt()) {
                result = result.union(update(statement.asExpressionStmt().getExpression(), names, depth - 1));
            } else {
                return Link.UNKNOWN;
            }
            if (result != Link.LOST) {
                return result;
            }
        }
        return result;
    }

    private Link forward(TypeDeclaration<?> target, List<Expression> args, Map<String, Link> names, int depth) {
        if (depth <= 0) {
            return Link.UNKNOWN;
        }
        List<Link> forwarded = new ArrayList<>(args.size());
        Link result = Link.LOST;
        for (Expression expression : args) {
            Link value = evaluate(expression, names, depth - 1);
            result = result.union(value);
            forwarded.add(value);
        }
        if (target == null || result == Link.LOST) {
            return result;
        }
        return invoke(target, args, forwarded, depth - 1);
    }

    private Link update(Expression step, Map<String, Link> names, int depth) {
        if (step instanceof VariableDeclarationExpr locals) {
            for (VariableDeclarator local : locals.getVariables()) {
                names.put(local.getNameAsString(), local.getInitializer()
                        .map(value -> evaluate(value, names, depth)).orElse(Link.UNKNOWN));
            }
            return Link.LOST;
        }
        if (step instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            Link value = evaluate(assignment.getValue(), names, depth);
            if (assignment.getTarget() instanceof NameExpr name && names.containsKey(name.getNameAsString())) {
                names.put(name.getNameAsString(), value);
                return Link.LOST;
            }
            // Поле может обслуживать собственный getCause(). Без доказательства не сигнализируем.
            return value == Link.LOST ? Link.LOST : Link.UNKNOWN;
        }
        if (step instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed"))
                && (call.getScope().isEmpty() || call.getScope().get().isThisExpr() || call.getScope().get().isSuperExpr())) {
            return evaluate(call.getArgument(0), names, depth);
        }
        return Link.UNKNOWN;
    }

    private Link evaluate(Expression expression, Map<String, Link> names, int depth) {
        if (depth <= 0 || ++expressions > MAX_EXPRESSIONS) {
            return Link.UNKNOWN;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof NameExpr name) {
            return names.getOrDefault(name.getNameAsString(), Link.UNKNOWN);
        }
        if (value.isLiteralExpr() || value.isBinaryExpr() || value.isClassExpr() || value.isUnaryExpr()) {
            return Link.LOST;
        }
        if (value instanceof ConditionalExpr choice) {
            Link whenTrue = evaluate(choice.getThenExpr(), names, depth - 1);
            Link whenFalse = evaluate(choice.getElseExpr(), names, depth - 1);
            return whenTrue == whenFalse ? whenTrue : Link.UNKNOWN;
        }
        if (value instanceof ObjectCreationExpr nested && nested.getAnonymousClassBody().isEmpty()) {
            return forward(declaration(nested.getType()), nested.getArguments(), names, depth - 1);
        }
        if (value instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (TEXT.contains(method) && call.getArguments().isEmpty()
                    || (method.equals("format") || method.equals("valueOf"))
                    && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
                return Link.LOST;
            }
            if (method.equals("requireNonNull") && !call.getArguments().isEmpty()
                    && MethodCalls.isStaticCallOn(call, "java.util.Objects")) {
                return evaluate(call.getArgument(0), names, depth - 1);
            }
        }
        return Link.UNKNOWN;
    }

    private static TypeDeclaration<?> declaration(ClassOrInterfaceType type) {
        return ProjectDeclarations.of(type).find(type.getNameWithScope(), type).orElse(null);
    }

    private static TypeDeclaration<?> parent(TypeDeclaration<?> owner) {
        if (owner instanceof ClassOrInterfaceDeclaration type && type.getExtendedTypes().size() == 1) {
            return declaration(type.getExtendedTypes().get(0));
        }
        return null;
    }
}
