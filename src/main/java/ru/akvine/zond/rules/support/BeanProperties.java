package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Свойства объекта для Spring JDBC. Читаемость параметров и запись результата — разные контракты. */
public record BeanProperties(Map<String, String> readable, Map<String, String> writable,
                             Map<String, Type> propertyTypes) {
    private static final Set<String> GETTERS = Set.of("Getter", "Data", "Value");
    private static final Set<String> SETTERS = Set.of("Setter", "Data");

    public BeanProperties(Map<String, String> readable, Map<String, String> writable) {
        this(readable, writable, Map.of());
    }

    public static Optional<BeanProperties> of(Expression object) {
        Expression value = Nodes.unwrap(object);
        if (value instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent()) {
            return Optional.empty();
        }
        Optional<String> type = value.isObjectCreationExpr()
                ? Optional.of(value.asObjectCreationExpr().getType().getNameWithScope()) : LocalTypes.typeOf(value);
        return type.flatMap(name -> ProjectDeclarations.of(value).find(name, value))
                .flatMap(BeanProperties::of);
    }

    public static Optional<BeanProperties> of(TypeDeclaration<?> owner) {
        if (owner instanceof ClassOrInterfaceDeclaration type && (type.isInterface() || type.isAbstract())) {
            return Optional.empty();
        }
        Map<String, Type> readable = new LinkedHashMap<>();
        Map<String, String> writable = new LinkedHashMap<>();
        ProjectDeclarations declarations = ProjectDeclarations.of(owner);
        List<TypeDeclaration<?>> hierarchy = new ArrayList<>();
        hierarchy.add(owner);
        hierarchy.addAll(declarations.ancestors(owner));
        for (TypeDeclaration<?> type : hierarchy) {
            if (Annotations.has(type, "Accessors") || !complete(type, declarations)) {
                return Optional.empty();
            }
            if (type instanceof RecordDeclaration record) {
                for (Parameter component : record.getParameters()) {
                    readable.putIfAbsent(component.getNameAsString(), component.getType());
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                collectMethod(method, readable, writable);
            }
            for (FieldDeclaration field : type.getFields()) {
                if (!field.isStatic()) {
                    collectGenerated(type, field, readable, writable);
                }
            }
        }
        Map<String, String> names = new LinkedHashMap<>();
        names.put("class", "Class");
        readable.forEach((name, type) -> names.put(name, LocalTypes.typeName(type)));
        return Optional.of(new BeanProperties(Map.copyOf(names), Map.copyOf(writable), Map.copyOf(readable)));
    }

    private static boolean complete(TypeDeclaration<?> type, ProjectDeclarations declarations) {
        for (ClassOrInterfaceType parent : ProjectDeclarations.declaredParents(type)) {
            String name = parent.getNameAsString();
            if (!name.equals("Object") && !name.equals("Serializable") && !name.equals("Cloneable")
                    && declarations.find(parent.getNameWithScope(), parent).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static void collectMethod(MethodDeclaration method, Map<String, Type> readable,
                                      Map<String, String> writable) {
        if (method.isStatic() || !method.isPublic() && !(method.getParentNode().orElse(null)
                instanceof ClassOrInterfaceDeclaration type && type.isInterface())) {
            return;
        }
        String name = method.getNameAsString();
        if (method.getParameters().isEmpty() && !method.getType().isVoidType()) {
            if (name.startsWith("get") && name.length() > 3) {
                readable.putIfAbsent(property(name.substring(3)), method.getType());
            } else if (name.startsWith("is") && name.length() > 2 && method.getType().asString().equals("boolean")) {
                readable.putIfAbsent(property(name.substring(2)), method.getType());
            }
        } else if (name.startsWith("set") && name.length() > 3 && method.getParameters().size() == 1) {
            String target = property(name.substring(3));
            String parameter = LocalTypes.typeName(method.getParameter(0).getType());
            writable.merge(target, parameter, (first, second) -> first.equals(second) ? first : "");
        }
    }

    private static void collectGenerated(TypeDeclaration<?> owner, FieldDeclaration field,
                                         Map<String, Type> readable, Map<String, String> writable) {
        boolean getter = Annotations.hasAny(owner, GETTERS) || Annotations.has(field, "Getter");
        boolean setter = !field.isFinal() && (Annotations.hasAny(owner, SETTERS) || Annotations.has(field, "Setter"));
        for (VariableDeclarator variable : field.getVariables()) {
            String name = variable.getNameAsString();
            String type = LocalTypes.typeName(variable.getType());
            if (type.equals("boolean") && name.startsWith("is") && name.length() > 2
                    && Character.isUpperCase(name.charAt(2))) {
                name = property(name.substring(2));
            }
            if (getter) {
                readable.putIfAbsent(name, variable.getType());
            }
            if (setter) {
                writable.putIfAbsent(name, type);
            }
        }
    }

    // Introspector.decapitalize сохраняет аббревиатуру в getURL().
    private static String property(String suffix) {
        if (suffix.length() > 1 && Character.isUpperCase(suffix.charAt(0)) && Character.isUpperCase(suffix.charAt(1))) {
            return suffix;
        }
        return PropertyAccess.decapitalize(suffix);
    }
}
