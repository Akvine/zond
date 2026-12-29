package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.Handlers;
import ru.akvine.zond.rules.support.LineBreakPattern;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogConstraints;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.ValidationGroups;

import java.util.Set;

/** Группы, применённые к конкретному значению запроса. Через границу вложенного объекта переносит только @Valid. */
public record CheckedLogBody(LogValueType type, ValidationGroups groups, boolean constrained) {
    public static final CheckedLogBody NONE = new CheckedLogBody(LogValueType.UNKNOWN, null, false);
    private static final Set<String> BODY = Set.of("RequestBody", "RequestPart", "ModelAttribute");

    public static CheckedLogBody read(Expression input, Expression site, CheckedLogBody context, ProjectClasses classes, int depth) {
        if (depth >= 8) {
            return NONE;
        }
        Expression current = LocalTypes.initialExpression(input);
        if (current instanceof NameExpr name) {
            Node declaration = LocalTypes.findDeclaration(name).orElse(null);
            if (declaration instanceof Parameter parameter) {
                if (parameter.getParentNode().orElse(null) instanceof RecordDeclaration record
                        && context.type().declaration() == record) {
                    return context.property(name.getNameAsString(), null);
                }
                return validated(parameter, name, site, classes);
            }
            if (declaration instanceof VariableDeclarator member
                    && member.getParentNode().orElse(null) instanceof FieldDeclaration
                    && member.getParentNode().flatMap(Node::getParentNode).orElse(null) == context.type().declaration()) {
                return context.property(name.getNameAsString(), null);
            }
        }
        if (current instanceof FieldAccessExpr access) {
            CheckedLogBody receiver = access.getScope().isThisExpr() ? context
                    : read(access.getScope(), site, context, classes, depth + 1);
            return receiver.property(access.getNameAsString(), null);
        }
        if (current instanceof MethodCallExpr call && call.getArguments().isEmpty()) {
            CheckedLogBody receiver = call.getScope().isEmpty() || call.getScope().get().isThisExpr()
                    ? context : read(call.getScope().get(), site, context, classes, depth + 1);
            if (receiver.groups() != null) {
                String accessor = call.getNameAsString();
                return receiver.property(PropertyAccess.readProperty(accessor).orElse(accessor), accessor);
            }
        }
        return NONE;
    }

    public static CheckedLogBody validated(Parameter input, NameExpr use, Expression site, ProjectClasses classes) {
        if (!(input.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || ConstantValues.isReassigned(input)) {
            return NONE;
        }
        Handlers.Handler handler = Handlers.of(method, classes).orElse(null);
        if (handler == null || !handler.hasAnnotation(input, BODY)) {
            return NONE;
        }
        Parameter target = Constraints.cascaded(input) || LogConstraints.validation(input).isPresent()
                ? input : handler.declared(input);
        if (!Constraints.cascaded(target) && LogConstraints.validation(target).isEmpty()
                || !LogConstraints.accepted(input, site) || !LogBodyWrites.unchanged(input, site, method)) {
            return NONE;
        }
        return new CheckedLogBody(LogValueType.of(use, 0), ValidationGroups.requested(target).converted(target), false);
    }

    public CheckedLogBody property(String name, String getter) {
        if (groups == null) {
            return NONE;
        }
        TypeDeclaration<?> owner = type.declaration();
        if (owner == null) {
            return NONE;
        }
        ValidationGroups active = groups.localTo(owner);
        NodeWithAnnotations<?> field = member(owner, name);
        MethodDeclaration method = getter == null ? null : type.method(getter);
        boolean direct = getter == null || owner instanceof RecordDeclaration && name.equals(getter) && method == null
                || owner instanceof ClassOrInterfaceDeclaration entity && DirectProperties.directGetter(entity, name, getter);
        int mask = 0;
        ValidationGroups nested = null;
        if (direct && field != null) {
            mask = LogConstraints.excluded(field, active);
            if (Constraints.cascaded(field)) {
                nested = groups.converted(field);
            }
        }
        if (method != null && getter.startsWith("get")) {
            mask |= LogConstraints.excluded(method, active);
            if (Constraints.cascaded(method)) {
                nested = groups.converted(method);
            }
        }
        if (nested == null && mask != LineBreakPattern.BOTH) {
            return NONE;
        }
        LogValueType result = method == null ? type.field(name) : type.member(method.getType());
        return new CheckedLogBody(result, nested, mask == LineBreakPattern.BOTH);
    }

    public static NodeWithAnnotations<?> member(TypeDeclaration<?> owner, String name) {
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                if (component.getNameAsString().equals(name)) {
                    return component;
                }
            }
        }
        return DeclaredMembers.of(owner).field(name).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).map(FieldDeclaration.class::cast).orElse(null);
    }
}
