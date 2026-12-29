package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;
import java.util.Set;

public final class LibraryTypes {
    private LibraryTypes() {
    }

    public static Optional<Type> declared(Expression value) {
        return LocalTypes.findDeclaration(value).flatMap(LibraryTypes::declarationType);
    }

    public static Optional<Type> declarationType(Node node) {
        if (node instanceof Parameter parameter) {
            return Optional.of(parameter.getType());
        }
        if (node instanceof VariableDeclarator variable) {
            return Optional.of(variable.getType());
        }
        return Optional.empty();
    }

    public static Optional<Type> argument(Type type, int index) {
        return type.toClassOrInterfaceType().flatMap(named -> named.getTypeArguments())
                .filter(arguments -> arguments.size() > index).map(arguments -> arguments.get(index));
    }

    public static Optional<TypeParameter> parameter(Node usage, String name) {
        for (Node scope = usage; scope != null; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof NodeWithTypeParameters<?> owner) {
                for (TypeParameter parameter : owner.getTypeParameters()) {
                    if (parameter.getNameAsString().equals(name)) {
                        return Optional.of(parameter);
                    }
                }
            }
        }
        return Optional.empty();
    }

    public static boolean matches(Expression value, Set<String> names) {
        String name = LocalTypes.typeOf(value).orElse("");
        if (!names.contains(name)) {
            return false;
        }
        return Types.resolve(value).map(type -> type.isReferenceType()
                && isLibrary(type.asReferenceType().getQualifiedName())).orElseGet(() ->
                value.findCompilationUnit().filter(unit -> unit.getTypes().stream()
                        .noneMatch(type -> type.getNameAsString().equals(name)))
                        .filter(unit -> unit.getImports().stream().noneMatch(item ->
                                item.getNameAsString().endsWith("." + name) && !isLibrary(item.getNameAsString())))
                        .isPresent());
    }

    /** Проверяет конкретный класс библиотеки, включая одноимённые типы и явные импорты проекта. */
    public static boolean isType(Expression value, String qualifiedName) {
        Expression source = Nodes.unwrap(value);
        if (source.isObjectCreationExpr()) {
            return isType(source.asObjectCreationExpr().getType(), qualifiedName);
        }
        if (source.isCastExpr()) {
            return isType(source.asCastExpr().getType(), qualifiedName);
        }
        int split = qualifiedName.lastIndexOf('.');
        String name = qualifiedName.substring(split + 1);
        if (LocalTypes.typeOf(value).filter(name::equals).isEmpty()) {
            return false;
        }
        return Types.resolve(value).map(type -> type.isReferenceType()
                && type.asReferenceType().getQualifiedName().equals(qualifiedName)).orElseGet(() ->
                declared(value).map(type -> isType(type, qualifiedName))
                        .orElseGet(() -> imported(value, qualifiedName, name)));
    }

    public static boolean isType(Type type, String qualifiedName) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String written = type.asClassOrInterfaceType().getNameWithScope();
        if (written.contains(".")) {
            return written.equals(qualifiedName);
        }
        if (!qualifiedName.endsWith("." + written)) {
            return false;
        }
        return Types.resolve(type).map(resolved -> resolved.isReferenceType()
                && resolved.asReferenceType().getQualifiedName().equals(qualifiedName))
                .orElseGet(() -> imported(type, qualifiedName, written));
    }

    public static boolean imported(Node value, String qualifiedName, String name) {
        if (ProjectDeclarations.of(value).find(name, value).isPresent() || parameter(value, name).isPresent()) {
            return false;
        }
        return value.findCompilationUnit().map(unit -> {
            Optional<String> explicit = unit.getImports().stream()
                    .filter(item -> !item.isAsterisk() && item.getNameAsString().endsWith("." + name))
                    .map(item -> item.getNameAsString()).findFirst();
            if (explicit.isPresent()) {
                return explicit.get().equals(qualifiedName);
            }
            String namespace = qualifiedName.substring(0, qualifiedName.lastIndexOf('.'));
            return namespace.equals("java.lang") || unit.getImports().stream().anyMatch(item ->
                    item.isAsterisk() && !item.isStatic() && item.getNameAsString().equals(namespace));
        }).orElse(false);
    }

    /** Проверяем отсутствие конфликтующих типов. Для фрагмента с неполными импортами возможна лишь оценка. */
    public static boolean compatible(Expression scope, String name, String owner) {
        Expression receiver = Nodes.unwrap(scope);
        Type type = receiver.isObjectCreationExpr() ? receiver.asObjectCreationExpr().getType()
                : receiver.isCastExpr() ? receiver.asCastExpr().getType() : declared(receiver).orElse(null);
        if (type != null && type.isClassOrInterfaceType() && type.asClassOrInterfaceType().getScope().isPresent()) {
            return owner.equals(type.asClassOrInterfaceType().getNameWithScope());
        }
        if (ProjectDeclarations.of(scope).find(name, scope).isPresent()) {
            return false;
        }
        return scope.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> item.getNameAsString().endsWith("." + name)
                        && !item.getNameAsString().equals(owner));
    }

    /** Подходит и для фрагмента с неполными импортами, если нет явного конфликта с типом проекта. */
    public static boolean compatible(Type type, String qualifiedName) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String written = type.asClassOrInterfaceType().getNameWithScope();
        if (written.contains(".")) {
            return written.equals(qualifiedName);
        }
        if (!qualifiedName.endsWith("." + written) || ProjectDeclarations.of(type).find(written, type).isPresent()
                || parameter(type, written).isPresent()) {
            return false;
        }
        return type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getNameAsString().endsWith("." + written)
                        && !item.getNameAsString().equals(qualifiedName));
    }

    public static boolean isLibrary(String qualifiedName) {
        return qualifiedName.startsWith("java.") || qualifiedName.startsWith("com.google.common.");
    }
}
