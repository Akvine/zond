package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Отделяет реализацию унаследованной перегрузки от её использования клиентским кодом. */
public final class PreparedDelegation {
    private PreparedDelegation() {
    }

    public static boolean forwards(MethodCallExpr call, Node owner) {
        if (!(owner instanceof MethodDeclaration method) || method.isStatic()
                || !method.getNameAsString().equals(call.getNameAsString())
                || method.getParameters().size() != call.getArguments().size()
                || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> declaring)
                || !prepared(declaring)) {
            return false;
        }
        Node target = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        if (target == null || !(target.getParentNode().orElse(null) instanceof FieldDeclaration)
                || Nodes.isInNestedScope(call, method)) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (ConstantValues.isReassigned(parameter)
                    || LocalTypes.aliasRoot(call.getArgument(i)).orElse(null) != parameter) {
                return false;
            }
        }
        return true;
    }

    public static boolean implementsPrepared(Expression scope) {
        if (scope instanceof ObjectCreationExpr object) {
            return prepared(object.getType());
        }
        return LibraryTypes.declared(scope).flatMap(type -> type.toClassOrInterfaceType())
                .map(PreparedDelegation::prepared).orElse(false);
    }

    private static boolean prepared(ClassOrInterfaceType type) {
        if (contract(type)) {
            return true;
        }
        return ProjectDeclarations.of(type).find(type.getNameWithScope(), type)
                .filter(PreparedDelegation::prepared).isPresent();
    }

    private static boolean prepared(TypeDeclaration<?> owner) {
        return direct(owner) || ProjectDeclarations.of(owner).ancestors(owner).stream()
                .anyMatch(PreparedDelegation::direct);
    }

    private static boolean direct(TypeDeclaration<?> owner) {
        return ProjectDeclarations.declaredParents(owner).stream().anyMatch(PreparedDelegation::contract);
    }

    private static boolean contract(ClassOrInterfaceType type) {
        String name = type.getNameAsString();
        return (name.equals("PreparedStatement") || name.equals("CallableStatement"))
                && LibraryTypes.isType(type, "java.sql." + name);
    }
}
