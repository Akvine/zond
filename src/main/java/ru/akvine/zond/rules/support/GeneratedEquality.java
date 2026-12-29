package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.LombokEntityMethods.EQUALITY;

/** Состояние, которое действительно использует сгенерированный Lombok equals. */
public final class GeneratedEquality {
    private GeneratedEquality() {
    }

    public static Optional<String> difference(ClassOrInterfaceDeclaration parent,
                                               ClassOrInterfaceDeclaration child, boolean direct) {
        boolean getters = !option(parent, "doNotUseGetters").orElse(direct);
        Set<String> included = LombokEntityMethods.directFields(parent, EQUALITY);
        for (FieldDeclaration field : parent.getFields()) {
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (!included.contains(name)) {
                    continue;
                }
                MethodDeclaration getter = getters ? getter(parent, child, variable) : null;
                if (getter != null ? !constant(getter) : !field.isFinal() || !EqualityState.fixed(variable)) {
                    return Optional.of(name);
                }
            }
        }
        for (MethodDeclaration method : parent.getMethods()) {
            if (!method.isStatic() && method.getParameters().isEmpty()
                    && LombokEntityMethods.marked(method, EQUALITY, "Include")) {
                MethodDeclaration selected = dispatch(child, method);
                if (!constant(selected)) {
                    return Optional.of(method.getNameAsString() + "()");
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<Boolean> option(ClassOrInterfaceDeclaration type, String key) {
        return Annotations.find(type, EQUALITY).filter(annotation -> AnnotationOrigin.matches(annotation, "lombok"))
                .stream().flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of(key)).stream())
                .map(ConstantValues::condition).flatMap(Optional::stream).findFirst();
    }

    public static MethodDeclaration getter(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child,
                                           VariableDeclarator variable) {
        String name = variable.getNameAsString();
        String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        boolean bool = variable.getTypeAsString().equals("boolean");
        String property = bool && name.startsWith("is") && name.length() > 2 && Character.isUpperCase(name.charAt(2))
                ? name.substring(2) : suffix;
        String preferred = bool ? "is" + property : "get" + property;
        LombokAccessors accessors = LombokAccessors.of(parent);
        String[] candidates = bool ? new String[]{preferred, "get" + property, "is" + suffix, "get" + suffix, name}
                : new String[]{preferred, name};
        for (String candidate : candidates) {
            boolean generated = accessors.readField(candidate).filter(name::equals).isPresent();
            if (!generated && candidate.equals(name)) {
                continue;
            }
            MethodDeclaration declared = accessor(parent, candidate);
            if (declared != null) {
                return dispatch(child, declared);
            }
            if (generated) {
                return accessor(child, candidate);
            }
        }
        return null;
    }

    public static MethodDeclaration dispatch(ClassOrInterfaceDeclaration child, MethodDeclaration method) {
        if (!method.isFinal() && !method.isPrivate()) {
            MethodDeclaration override = accessor(child, method.getNameAsString());
            if (override != null) {
                return override;
            }
        }
        return method;
    }

    public static MethodDeclaration accessor(ClassOrInterfaceDeclaration type, String name) {
        for (MethodDeclaration method : DeclaredMembers.of(type).methods(name)) {
            if (method.getParameters().isEmpty() && !method.isStatic()) {
                return method;
            }
        }
        return null;
    }

    public static boolean constant(MethodDeclaration method) {
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1
                || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
        return value != null && (value.isNullLiteralExpr() || value.isClassExpr() || ConstantValues.evaluate(value).isPresent());
    }
}
