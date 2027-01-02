package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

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
                                item.getName().getIdentifier().equals(name) && !isLibrary(item.getNameAsString())))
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
        CompilationUnit unit = value.findCompilationUnit().orElse(null);
        int split = qualifiedName.lastIndexOf('.');
        if (unit == null || split < 0) {
            return false;
        }
        boolean implicit = qualifiedName.startsWith("java.lang.") && split == "java.lang".length();
        for (ImportDeclaration item : unit.getImports()) {
            if (!item.isAsterisk()) {
                if (item.getName().getIdentifier().equals(name)) {
                    return item.getNameAsString().equals(qualifiedName);
                }
            } else if (!implicit && !item.isStatic()) {
                String packageName = item.getNameAsString();
                implicit = packageName.length() == split && qualifiedName.startsWith(packageName);
            }
        }
        return implicit;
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
                .noneMatch(item -> item.getName().getIdentifier().equals(name)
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
                .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(written)
                        && !item.getNameAsString().equals(qualifiedName));
    }

    public static boolean isLibrary(String qualifiedName) {
        return qualifiedName.startsWith("java.") || qualifiedName.startsWith("com.google.common.");
    }

    /** Имя типа из исходников с учётом явного импорта внешнего или вложенного класса. */
    public static String qualifiedName(ClassOrInterfaceType type) {
        TypeDeclaration<?> declared = ProjectDeclarations.of(type).writtenType(type).orElse(null);
        String written = type.getNameWithScope();
        if (declared != null) {
            return declared.getFullyQualifiedName().orElse(written);
        }
        int split = written.indexOf('.');
        String first = split < 0 ? written : written.substring(0, split);
        if (!first.isEmpty() && Character.isUpperCase(first.charAt(0)) && type.findCompilationUnit().isPresent()) {
            String suffix = "." + first;
            for (String imported : TypeImports.of(type.findCompilationUnit().get()).explicit()) {
                if (imported.endsWith(suffix)) {
                    return imported + written.substring(first.length());
                }
            }
        }
        return written;
    }
}
