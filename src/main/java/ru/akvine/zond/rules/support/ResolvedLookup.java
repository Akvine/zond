package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.flow.BytecodeContracts;

import java.util.Optional;
import java.util.Set;

public final class ResolvedLookup {
    private static final String MAP = "java.util.Map";
    private static final String COLLECTION = "java.util.Collection";
    private static final Set<String> VALUE_TYPES = Set.of(
            "java.lang.String", "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte",
            "java.lang.Boolean", "java.lang.Character", "java.lang.Float", "java.lang.Double",
            "java.util.UUID", "java.time.LocalDate", "java.time.LocalDateTime", "java.time.Instant");
    private static final Set<String> ELEMENT_METHODS = Set.of("contains", "indexOf", "lastIndexOf");

    private ResolvedLookup() {
    }

    /** Проверяем сигнатуру выбранной перегрузки, в том числе у наследников Map и Collection. */
    public static Optional<String> problem(MethodCallExpr call, Expression receiver, Expression key) {
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (count > 2 || count == 0 || count == 2 && !method.equals("remove") && !method.equals("getOrDefault")) {
            return Optional.empty();
        }
        boolean compareValue = count == 2 && method.equals("remove");
        Optional<String> actual = referenceName(key);
        if (actual.isEmpty() && !compareValue) {
            return Optional.empty();
        }
        GenericSignatures.Signature signature = GenericSignatures.of(call).orElse(null);
        if (signature == null || !signature.owner().startsWith("java.util.") || !signature.acceptsObject(0)) {
            return Optional.empty();
        }
        if (ELEMENT_METHODS.contains(method) || method.equals("remove") && count == 1
                && GenericSignatures.project(receiver, COLLECTION).isPresent()) {
            return actual.flatMap(name -> mismatch(receiver, COLLECTION, 0, key, name, "элемента коллекции"));
        }
        if (method.equals("containsValue")) {
            return actual.flatMap(name -> mismatch(receiver, MAP, 1, key, name, "значения Map"));
        }
        Optional<String> problem = actual.flatMap(name -> mismatch(receiver, MAP, 0, key, name, "ключа Map"));
        if (problem.isEmpty() && compareValue && signature.acceptsObject(1)) {
            Expression value = call.getArgument(1);
            return referenceName(value).flatMap(name -> mismatch(receiver, MAP, 1, value, name, "значения Map"));
        }
        return problem;
    }

    public static Optional<String> mismatch(Expression receiver, String target, int index, Expression value,
                                            String actual, String role) {
        Optional<String> expected = GenericSignatures.typeArgument(receiver, target, index);
        if (expected.isEmpty() || expected.get().equals(actual)) {
            return Optional.empty();
        }
        boolean knownExpected = VALUE_TYPES.contains(expected.get());
        boolean knownActual = VALUE_TYPES.contains(actual);
        if (!(knownExpected && (knownActual || requiresOwnClass(value, actual))
                || knownActual && requiresOwnClass(receiver, expected.get()))) {
            return Optional.empty();
        }
        return Optional.of("ожидаемый тип " + role + " — " + expected.get()
                + ", передан " + actual + ". Проверьте преобразование перед поиском");
    }

    public static Optional<String> equality(MethodCallExpr call, Expression receiver, Expression argument) {
        Optional<String> right = referenceName(argument);
        if (right.isEmpty() || !VALUE_TYPES.contains(right.get())) {
            return Optional.empty();
        }
        Optional<String> left = referenceName(receiver);
        if (left.isEmpty() || left.equals(right) || !requiresOwnClass(receiver, left.get())) {
            return Optional.empty();
        }
        // equals(String) не обязан следовать контракту equals(Object).
        return GenericSignatures.of(call).filter(signature -> signature.owner().equals(left.get())
                        && signature.parameters().size() == 1 && signature.acceptsObject(0))
                .map(signature -> "реализация " + signature.owner() + ".equals(Object) отклоняет объекты другого "
                        + "типа. Передан " + right.get() + ". Проверьте преобразование аргумента");
    }

    public static boolean requiresOwnClass(Expression value, String name) {
        if (name.startsWith("java.") || name.startsWith("javax.")
                || ProjectDeclarations.of(value).find(name, value).isPresent()) {
            return false;
        }
        return value.findCompilationUnit().filter(unit -> unit.containsData(BytecodeContracts.KEY))
                .map(unit -> unit.getData(BytecodeContracts.KEY).equalsRequiresOwner(name)).orElse(false);
    }

    public static Optional<String> referenceName(Expression value) {
        synchronized (Types.class) {
            try {
                return Types.resolve(value).filter(ResolvedType::isReferenceType)
                        .map(type -> type.asReferenceType().getQualifiedName());
            } catch (RuntimeException | StackOverflowError ignored) {
                return Optional.empty();
            }
        }
    }
}
