package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.Type;

/** Методы, которые могут вызываться по контракту JVM, JavaBeans и сериализаторов. */
public final class ImplicitMethods {
    private ImplicitMethods() {
    }

    public static boolean used(MethodDeclaration method, TypeDeclaration<?> owner) {
        String name = method.getNameAsString();
        int arity = method.getParameters().size();
        if (arity == 0 && owner instanceof RecordDeclaration record && !method.isStatic()
                && record.getParameters().stream().anyMatch(component -> component.getNameAsString().equals(name))) {
            return true;
        }
        if (accessor(method, name, arity)) {
            return true;
        }
        return switch (name) {
            case "hashCode", "toString", "clone", "finalize", "close", "readResolve", "writeReplace",
                    "readObjectNoData", "values" -> arity == 0;
            case "equals" -> arity == 1 && parameter(method, "java.lang.Object");
            case "readObject" -> arity == 1 && parameter(method, "java.io.ObjectInputStream");
            case "writeObject" -> arity == 1 && parameter(method, "java.io.ObjectOutputStream");
            case "valueOf" -> method.isStatic() && arity == 1;
            default -> false;
        };
    }

    public static boolean parameter(MethodDeclaration method, String qualifiedName) {
        Type type = method.getParameter(0).getType();
        if (!type.isClassOrInterfaceType() || method.getParameter(0).isVarArgs()) {
            return false;
        }
        String name = type.asClassOrInterfaceType().getNameAsString();
        return qualifiedName.endsWith("." + name)
                && MethodSignatures.qualifiedName(type.asClassOrInterfaceType()).filter(actual ->
                !actual.equals(qualifiedName)).isEmpty();
    }

    public static boolean accessor(MethodDeclaration method, String name, int arity) {
        if (property(name, "get") && !method.getType().isVoidType()) {
            return arity == 0 || arity == 1 && indexed(method);
        }
        if (property(name, "set")) {
            return arity == 1 || arity == 2 && indexed(method);
        }
        if (arity == 0 && property(name, "is")) {
            Class<?> type = InvocationType.known(method.getType());
            return type == boolean.class || type == Boolean.class;
        }
        return false;
    }

    public static boolean indexed(MethodDeclaration method) {
        return !method.getParameter(0).isVarArgs()
                && method.getParameter(0).getType().isPrimitiveType()
                && method.getParameter(0).getType().asString().equals("int");
    }

    public static boolean property(String name, String prefix) {
        return name.length() > prefix.length() && name.startsWith(prefix)
                && Character.isUpperCase(name.charAt(prefix.length()));
    }
}
