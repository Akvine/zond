package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.Type;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class EqualityOperands {
    private static final Set<String> MATCH = Set.of("anyMatch", "noneMatch", "allMatch", "filter");
    private static final Set<String> FINAL_TYPES = Set.of(
            "String", "Integer", "Long", "Byte", "Short", "Double", "Float", "Boolean", "Character",
            "LocalDate", "LocalDateTime", "Instant", "UUID");

    private EqualityOperands() {
    }

    public record Pair(String left, String right) {}

    public static Optional<Pair> predicate(MethodCallExpr call) {
        if (call.getArguments().size() == 1 && MATCH.contains(call.getNameAsString())
                && call.getScope().filter(scope -> LibraryTypes.matches(scope, Set.of("Stream"))).isPresent()) {
            Optional<String> element = call.getScope().flatMap(LibraryTypes::declared)
                    .flatMap(type -> LibraryTypes.argument(type, 0)).map(LocalTypes::typeName);
            return element.flatMap(type -> expectedValue(Nodes.unwrap(call.getArgument(0)))
                    .map(value -> new Pair(type, value)));
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (call.getArgument(i) instanceof MethodReferenceExpr reference
                    && reference.getIdentifier().equals("isEqual") && isPredicate(reference.getScope())) {
                return targetParameter(call, i).flatMap(EqualityOperands::predicateFactory);
            }
        }
        return Optional.empty();
    }

    public static Optional<String> expectedValue(Expression predicate) {
        if (predicate instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("equals")) {
            Expression scope = reference.getScope();
            if (scope.isTypeExpr() && scope.asTypeExpr().getType().isClassOrInterfaceType()) {
                String name = scope.asTypeExpr().getType().asString();
                return LocalTypes.findDeclaration(scope, name).flatMap(LocalTypes::declaredType)
                        .or(() -> LocalTypes.typeOf(scope));
            }
            return LocalTypes.typeOf(scope);
        }
        if (predicate instanceof MethodCallExpr call && call.getNameAsString().equals("isEqual")
                && call.getArguments().size() == 1 && !Types.isDeclaredInProject(call)) {
            boolean jdk = call.getScope().map(EqualityOperands::isPredicate).orElseGet(() ->
                    call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                            .anyMatch(item -> item.isStatic()
                                    && item.getNameAsString().equals("java.util.function.Predicate.isEqual")));
            if (jdk) {
                return LocalTypes.typeOf(call.getArgument(0));
            }
        }
        return Optional.empty();
    }

    public static boolean isPredicate(Expression scope) {
        String name = scope.toString();
        if (name.equals("java.util.function.Predicate")) {
            return true;
        }
        return name.equals("Predicate") && scope.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.getNameAsString().equals("java.util.function.Predicate")
                        || item.isAsterisk() && item.getNameAsString().equals("java.util.function"));
    }

    public static Optional<Type> targetParameter(MethodCallExpr call, int index) {
        Optional<MethodDeclaration> target = Types.declaration(call);
        if (target.isEmpty() && call.getScope().isEmpty()
                && call.findAncestor(TypeDeclaration.class).orElse(null) instanceof TypeDeclaration<?> owner) {
            List<MethodDeclaration> matches = owner.getMethodsByName(call.getNameAsString()).stream()
                    .filter(method -> MethodCalls.matches(method, call)).toList();
            if (matches.size() == 1) {
                target = Optional.of(matches.getFirst());
            }
        }
        return target.filter(method -> method.getParameters().size() > index)
                .map(method -> method.getParameter(index).getType());
    }

    public static Optional<Pair> predicateFactory(Type function) {
        if (!LocalTypes.typeName(function).equals("Function")) {
            return Optional.empty();
        }
        Optional<Type> argument = LibraryTypes.argument(function, 0);
        Optional<Type> tested = LibraryTypes.argument(function, 1)
                .filter(type -> LocalTypes.typeName(type).equals("Predicate"))
                .flatMap(type -> LibraryTypes.argument(type, 0));
        return argument.flatMap(first -> tested.map(second ->
                new Pair(LocalTypes.typeName(first), LocalTypes.typeName(second))));
    }

    public static Optional<String> specialMismatch(Expression left, Expression right) {
        Optional<Type> first = classBound(left);
        if (first.isPresent()) {
            Optional<Type> second = classBound(right);
            if (second.isPresent() && disjoint(first.get(), second.get())) {
                return Optional.of("несовместимые ограничения Class для " + first.get() + " и " + second.get()
                        + ". Ненулевые объекты Class не совпадут");
            }
        }
        if (right.isStringLiteralExpr() && cannotBeString(left)) {
            return Optional.of("тип получателя несовместим с java.lang.String. Проверьте аргумент equals");
        }
        return Optional.empty();
    }

    public static Optional<Type> classBound(Expression expression) {
        if (expression.isClassExpr()) {
            Type literal = expression.asClassExpr().getType();
            return literal.isClassOrInterfaceType() ? Optional.of(literal) : Optional.empty();
        }
        return LibraryTypes.declared(expression)
                .filter(type -> LocalTypes.typeName(type).equals("Class"))
                .flatMap(type -> LibraryTypes.argument(type, 0))
                .flatMap(type -> type.isWildcardType()
                        ? type.asWildcardType().getExtendedType().map(bound -> bound) : Optional.of(type));
    }

    public static boolean disjoint(Type first, Type second) {
        if (!first.isClassOrInterfaceType() || !second.isClassOrInterfaceType()) {
            return false;
        }
        String a = LocalTypes.typeName(first);
        String b = LocalTypes.typeName(second);
        if (a.equals(b)) {
            return false;
        }
        if (FINAL_TYPES.contains(a) && FINAL_TYPES.contains(b)) {
            return true;
        }
        Optional<CompilationUnit> file = first.findCompilationUnit();
        return file.isPresent() && localFinalClass(file.get(), a) && localFinalClass(file.get(), b);
    }

    public static boolean localFinalClass(CompilationUnit unit, String name) {
        return unit.findFirst(ClassOrInterfaceDeclaration.class, type -> type.isFinal()
                && !type.isInterface() && type.getNameAsString().equals(name)).isPresent();
    }

    public static boolean cannotBeString(Expression receiver) {
        Optional<Type> declared = LibraryTypes.declared(receiver);
        if (declared.isEmpty()) {
            return false;
        }
        String name = LocalTypes.typeName(declared.get());
        if (name.equals("String") && declared.get().asString().equals("String")) {
            return localInterface(receiver, name);
        }
        return LibraryTypes.parameter(receiver, name).stream()
                .flatMap(parameter -> parameter.getTypeBound().stream())
                .anyMatch(bound -> localInterface(receiver, bound.getNameAsString()));
    }

    public static boolean localInterface(Expression receiver, String name) {
        return receiver.findCompilationUnit().flatMap(unit -> unit.findFirst(ClassOrInterfaceDeclaration.class,
                type -> type.isInterface() && type.getNameAsString().equals(name)
                        && type.getMethodsByName("equals").isEmpty())).isPresent();
    }
}
