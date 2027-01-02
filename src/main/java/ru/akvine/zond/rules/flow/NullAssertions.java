package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Факт о проверенном значении действует только при нормальном возврате строгой проверки. */
public final class NullAssertions {
    private static final Set<String> FLUENT = Set.of("isNotNull", "isNotEmpty", "isNotBlank", "isPresent",
            "isInstanceOf", "isExactlyInstanceOf", "hasSize", "hasSizeGreaterThan", "hasSizeGreaterThanOrEqualTo");
    private static final Set<String> MESSAGE_FIRST = Set.of("org.junit.Assert", "junit.framework.Assert",
            "org.springframework.test.util.AssertionErrors");
    private static final Set<String> PREDICATES = Set.of("hasText", "hasLength", "isNotNull");

    private NullAssertions() {
    }

    public static int checkedPosition(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (Types.isDeclaredInProject(call)) {
            return -1;
        }
        if (name.equals("assertNotNull") && call.getArguments().size() == 2
                && MESSAGE_FIRST.stream().anyMatch(owner -> LibrarySymbols.qualified(call, owner))) {
            return 1;
        }
        // StringUtils.hasText(x) возвращает boolean. Assert.hasText(x, ...) прерывает выполнение.
        if (PREDICATES.contains(name) && (Types.resolve(call).filter(type -> type.isPrimitive()
                && type.asPrimitive().describe().equals("boolean")).isPresent()
                || LibrarySymbols.qualified(call, "org.springframework.util.StringUtils")
                || LibrarySymbols.qualified(call, "org.apache.commons.lang3.StringUtils"))) {
            return -1;
        }
        return 0;
    }

    public static void checkedArgument(MethodCallExpr call, int index, List<FlowValue> arguments, FlowState state) {
        if (index >= arguments.size() || index < 0) {
            return;
        }
        String variable = FlowAccessPaths.key(call.getArgument(index), state);
        if (variable != null && state.get(variable) == arguments.get(index)) {
            refine(call, variable, state);
        }
    }

    public static void afterStatement(Expression statement, FlowState state) {
        if (!(statement instanceof MethodCallExpr call) || !FLUENT.contains(call.getNameAsString())) {
            return;
        }
        Expression subject = AssertedValues.subject(call).orElse(null);
        if (subject == null) {
            return;
        }
        String variable = FlowAccessPaths.key(subject, state);
        if (variable != null && call.findFirst(AssignExpr.class, write ->
                variable.equals(FlowAccessPaths.key(write.getTarget(), state))).isEmpty()) {
            refine(call, variable, state);
        }
    }

    private static void refine(MethodCallExpr check, String name, FlowState state) {
        FlowValue current = state.get(name);
        if (current != null && !current.isNotNull()) {
            state.refine(name, current.withNullness(FlowValue.Nullness.NOT_NULL,
                    "значение проверено вызовом " + check.getNameAsString(), check));
        }
    }
}
