package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;

/** Контейнеры, у которых equals сравнивает ссылки, хотя вызывающему часто нужны значения. */
public final class IdentityEquality {
    private static final Set<String> ATOMICS = Set.of("AtomicBoolean", "AtomicInteger", "AtomicIntegerArray",
            "AtomicLong", "AtomicLongArray", "AtomicReference", "AtomicReferenceArray",
            "DoubleAccumulator", "LongAccumulator", "DoubleAdder", "LongAdder");
    private static final Set<String> BUILDERS = Set.of("StringBuilder", "StringBuffer");
    private static final String ATOMIC_PACKAGE = "java.util.concurrent.atomic.";

    private IdentityEquality() {
    }

    public static Optional<String> problem(Expression first, Expression second, String a, String b) {
        if (first.equals(second)) {
            return Optional.empty();
        }
        if (a.equals(b) && ATOMICS.contains(a) && LibraryTypes.isType(first, ATOMIC_PACKAGE + a)
                && LibraryTypes.isType(second, ATOMIC_PACKAGE + b)) {
            String advice = switch (a) {
                case "LongAdder", "DoubleAdder" -> "Сравните результаты sum(), если нужны текущие суммы.";
                case "AtomicIntegerArray", "AtomicLongArray", "AtomicReferenceArray" ->
                        "Для проверки содержимого сравните длины и значения get(i).";
                case "AtomicReference" -> "Для сравнения хранимых объектов используйте Objects.equals(a.get(), b.get()).";
                default -> "Если нужны текущие значения, сравните результаты get().";
            };
            return Optional.of(a + ".equals сравнивает ссылки на контейнеры. " + advice
                    + " При конкурентных изменениях два чтения могут относиться к разным моментам времени.");
        }
        if (!BUILDERS.contains(a) && !BUILDERS.contains(b)) {
            return Optional.empty();
        }
        if (isText(first, a) && isText(second, b)) {
            return Optional.of("equals у " + a + " и " + b + " не сравнивает содержимое текста."
                    + " Если нужны символы, используйте String.contentEquals после проверки на null.");
        }
        return Optional.empty();
    }

    public static boolean isText(Expression value, String name) {
        return (name.equals("String") || BUILDERS.contains(name)) && LibraryTypes.isType(value, "java.lang." + name);
    }

    public static Optional<Expression> predicateArgument(MethodCallExpr test) {
        if (!test.getNameAsString().equals("test") || test.getArguments().size() != 1
                || !(test.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr predicate)
                || !predicate.getNameAsString().equals("isEqual") || predicate.getArguments().size() != 1
                || !MethodCalls.isStaticCallOn(predicate, "java.util.function.Predicate")) {
            return Optional.empty();
        }
        return Optional.of(predicate.getArgument(0));
    }
}
