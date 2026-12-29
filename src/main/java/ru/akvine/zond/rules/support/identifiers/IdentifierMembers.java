package ru.akvine.zond.rules.support.identifiers;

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
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.Types;

import java.util.List;

/** Для сообщения нужны оба свойства одного объекта, с типом ключа, из того же модуля и с учётом импорта. */
public record IdentifierMembers(ProjectClasses classes) {
    private static final int MAX_ANCESTORS = 12;

    public record Mismatch(IdentifierName expected, IdentifierName actual, String owner) {
    }

    public Mismatch mismatch(IdentifierLookup lookup) {
        IdentifierAccess access = lookup.access();
        IdentifierName actual = access.name();
        if (!lookup.expected().distinct(actual)) {
            return null;
        }
        String property = actual.property();
        TypeDeclaration<?> owner = declaringType(access.receiver());
        if (owner == null || lookup.indexedType() != null && lookup.indexedType() != owner
                || !matches(owner, lookup.expected().property(), lookup.kind())
                || !matches(owner, property, lookup.kind()) || aliases(owner, property, lookup.expected().property())
                || aliases(owner, lookup.expected().property(), property)) {
            return null;
        }
        return new Mismatch(lookup.expected(), actual, owner.getNameAsString());
    }

    public TypeDeclaration<?> declaringType(Expression receiver) {
        Type written = LibraryTypes.declared(receiver).orElse(null);
        if (written != null && written.isUnknownType()
                && LocalTypes.findDeclaration(receiver).orElse(null) instanceof Parameter parameter) {
            written = ElementTypes.of(parameter).orElse(null);
        }
        if (written != null && written.isClassOrInterfaceType() && !ElementTypes.isTypeVariable(written)) {
            return classes.resolveType(written.asClassOrInterfaceType()).orElse(null);
        }
        return Types.projectType(receiver).orElse(null);
    }

    public boolean matches(TypeDeclaration<?> owner, String name, String kind) {
        TypeDeclaration<?> current = owner;
        for (int level = 0; level < MAX_ANCESTORS && current != null; level++) {
            if (current instanceof RecordDeclaration record) {
                for (Parameter component : record.getParameters()) {
                    if (component.getNameAsString().equals(name)) {
                        return kind.equals(IdentifierLookup.kind(component.getType()));
                    }
                }
            }
            VariableDeclarator member = DeclaredMembers.of(current).field(name).orElse(null);
            if (member != null) {
                return member.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isStatic()
                        && kind.equals(IdentifierLookup.kind(member.getType()));
            }
            MethodDeclaration reader = getter(current, name);
            if (reader != null) {
                return kind.equals(IdentifierLookup.kind(reader.getType()));
            }
            current = current instanceof ClassOrInterfaceDeclaration type ? classes.parent(type).orElse(null) : null;
        }
        return false;
    }

    public static MethodDeclaration getter(TypeDeclaration<?> owner, String name) {
        DeclaredMembers members = DeclaredMembers.of(owner);
        String conventional = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (String candidate : List.of(conventional, name)) {
            for (MethodDeclaration method : members.methods(candidate)) {
                if (!method.isStatic() && method.getParameters().isEmpty()) {
                    return method;
                }
            }
        }
        return null;
    }

    public static boolean aliases(TypeDeclaration<?> owner, String name, String other) {
        MethodDeclaration getter = getter(owner, name);
        if (getter == null || getter.getBody().isEmpty()) {
            return false;
        }
        return getter.getBody().orElseThrow().findFirst(Expression.class, expression ->
                reads(expression, other) && !Nodes.isInNestedScope(expression, getter)).isPresent();
    }

    public static boolean reads(Expression expression, String other) {
        if (expression.isNameExpr()) {
            return expression.asNameExpr().getNameAsString().equals(other);
        }
        if (expression instanceof FieldAccessExpr access) {
            return access.getNameAsString().equals(other) && access.getScope().isThisExpr();
        }
        return expression instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()
                && PropertyAccess.readProperty(call).orElseGet(call::getNameAsString).equals(other);
    }
}
