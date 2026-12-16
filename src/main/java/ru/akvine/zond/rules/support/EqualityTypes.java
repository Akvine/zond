package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Доказательства несовместимости, для которых одного совпадения или различия имён недостаточно. */
public final class EqualityTypes {
    private static final Set<String> SCALARS = Set.of("String", "Integer", "Long", "Byte", "Short", "Double",
            "Float", "Boolean", "Character", "File", "UUID", "BigInteger", "BigDecimal", "int", "long", "byte",
            "short", "double", "float", "boolean", "char");
    // String — final. У аргумента String.equals может быть тип String или один из его супертипов.
    private static final Set<String> STRING_SUPERTYPES = Set.of("java.lang.String", "java.lang.Object",
            "java.lang.CharSequence", "java.io.Serializable", "java.lang.Comparable", "java.lang.constant.Constable",
            "java.lang.constant.ConstantDesc");
    private static final Set<String> COLLECTIONS = Set.of("Collection", "List", "Set", "ArrayList", "HashSet");

    private EqualityTypes() {
    }

    public static Optional<String> mismatch(Expression left, Expression right, String a, String b) {
        if (a.isEmpty() || b.isEmpty() || a.equals(b) || a.equals("Object") || b.equals("Object")) {
            return Optional.empty();
        }
        // Два массива проверяет ArrayMethodsRule. Object, Cloneable и Serializable могут хранить массив.
        if (a.endsWith("[]") || b.endsWith("[]")) {
            if (SCALARS.contains(a) || SCALARS.contains(b)) {
                return Optional.of("сравниваются массив и скаляр (" + a + " и " + b + "). Проверьте индекс элемента");
            }
            return Optional.empty();
        }
        if (SCALARS.contains(a) && SCALARS.contains(b)) {
            return Optional.empty();
        }
        if (a.equals("String") && LibraryTypes.isType(left, "java.lang.String") && excludesString(right)) {
            return Optional.of("значение типа " + b + " не может быть строкой. Проверьте аргумент String.equals");
        }
        TypeDeclaration<?> first = declaration(left, a);
        TypeDeclaration<?> second = declaration(right, b);
        if (first != null && second != null && first.isEnumDeclaration() && second.isEnumDeclaration()
                || incompatibleScalar(a, second) || incompatibleScalar(b, first)
                || siblings(first, second)) {
            return Optional.of("типы " + a + " и " + b + " несовместимы. Проверьте аргумент сравнения");
        }
        return Optional.empty();
    }

    public static boolean excludesString(Expression value) {
        return Types.resolve(value).filter(ResolvedType::isReferenceType)
                .map(type -> type.asReferenceType().getQualifiedName())
                .filter(name -> !STRING_SUPERTYPES.contains(name)).isPresent();
    }

    public static String operandType(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("next") && call.getArguments().isEmpty()) {
                Optional<String> element = call.getScope().flatMap(EqualityTypes::iteratorElement);
                if (element.isPresent()) {
                    return element.get();
                }
            }
            if (call.getScope().isPresent() && call.getScope().get().isNameExpr()) {
                Expression receiver = call.getScope().get();
                Optional<String> narrowed = LocalTypes.stableLocal(receiver).flatMap(VariableDeclarator::getInitializer)
                        .filter(Expression::isNameExpr).flatMap(alias -> covariantType(alias, call));
                if (narrowed.isPresent()) {
                    return narrowed.get();
                }
            }
        }
        return ArrayTextArguments.type(value);
    }

    public static Optional<String> iteratorElement(Expression iterator) {
        return LocalTypes.stableLocal(iterator).filter(variable -> LocalTypes.typeName(variable.getType()).equals("Iterator"))
                .flatMap(VariableDeclarator::getInitializer).filter(Expression::isMethodCallExpr)
                .map(Expression::asMethodCallExpr).filter(call -> call.getNameAsString().equals("iterator")
                        && call.getArguments().isEmpty()).flatMap(MethodCallExpr::getScope)
                .filter(value -> LibraryTypes.matches(value, COLLECTIONS))
                .flatMap(LibraryTypes::declared).flatMap(type -> LibraryTypes.argument(type, 0))
                .filter(Type::isClassOrInterfaceType).map(LocalTypes::typeName);
    }

    public static Optional<String> covariantType(Expression alias, MethodCallExpr call) {
        if (!call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        return Types.projectType(alias).flatMap(type -> {
            List<MethodDeclaration> candidates = type.getMethodsByName(call.getNameAsString()).stream()
                    .filter(method -> method.getParameters().isEmpty() && !method.isStatic()
                            && method.isAnnotationPresent("Override")).toList();
            return candidates.size() == 1 ? Optional.of(LocalTypes.typeName(candidates.getFirst().getType()))
                    : Optional.empty();
        });
    }

    public static TypeDeclaration<?> declaration(Expression value, String name) {
        if (SCALARS.contains(name)) {
            return null;
        }
        Optional<TypeDeclaration<?>> resolved = Types.projectType(value);
        if (resolved.isPresent() && resolved.get().getNameAsString().equals(name)) {
            return resolved.get();
        }
        if (Types.resolve(value).isPresent() && (!(value instanceof MethodCallExpr)
                || LocalTypes.typeOf(value).filter(name::equals).isPresent())) {
            return null;
        }
        return value.findCompilationUnit().flatMap(unit -> unit.findFirst(TypeDeclaration.class,
                type -> type.getNameAsString().equals(name))).orElse(null);
    }

    public static boolean incompatibleScalar(String scalar, TypeDeclaration<?> other) {
        if (!(other instanceof ClassOrInterfaceDeclaration type) || !type.getMethodsByName("equals").isEmpty()) {
            return false;
        }
        if (type.isInterface()) {
            return scalar.equals("String") && !type.getNameAsString().equals("String");
        }
        return SCALARS.contains(scalar) && type.getExtendedTypes().isEmpty();
    }

    public static boolean siblings(TypeDeclaration<?> left, TypeDeclaration<?> right) {
        if (!(left instanceof ClassOrInterfaceDeclaration a) || !(right instanceof ClassOrInterfaceDeclaration b)
                || a.isInterface() || b.isInterface() || a.getExtendedTypes().size() != 1
                || b.getExtendedTypes().size() != 1 || !a.getMethodsByName("equals").isEmpty()
                || !b.getMethodsByName("equals").isEmpty()) {
            return false;
        }
        String base = a.getExtendedTypes().get(0).getNameWithScope();
        return b.getExtendedTypes().get(0).getNameWithScope().equals(base)
                && a.findCompilationUnit().flatMap(unit -> unit.findFirst(ClassOrInterfaceDeclaration.class,
                parent -> parent.getNameAsString().equals(base) && parent.getExtendedTypes().isEmpty()
                        && parent.getMethodsByName("equals").isEmpty())).isPresent();
    }
}
