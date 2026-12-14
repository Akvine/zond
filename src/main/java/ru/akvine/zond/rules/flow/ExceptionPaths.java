package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import ru.akvine.zond.loaders.ProjectDeclarations;

/** Состояние в точке throw. Обработчики потребляют подходящие исключения в порядке объявления. */
final class ExceptionPaths {
    private static final Set<String> RUNTIME = Set.of(
            "IllegalArgumentException",
            "IllegalStateException",
            "ArithmeticException",
            "NumberFormatException",
            "IndexOutOfBoundsException",
            "ArrayIndexOutOfBoundsException",
            "NullPointerException",
            "ClassCastException",
            "RuntimeException",
            "UnsupportedOperationException",
            "SecurityException");

    private final Map<String, FlowState> pending = new HashMap<>();

    private boolean knownSource;

    public boolean hasKnownSource() {
        return knownSource;
    }

    public boolean hasUnknown() {
        return pending.containsKey("");
    }

    public void add(String type, FlowState state) {
        knownSource |= !type.isEmpty();
        pending.merge(type, state.copy(), FlowState::join);
    }

    public List<MethodContract.ExceptionalExit> exits(
            List<String> parameters, Set<String> assigned, Function<FlowState, Map<String, FlowValue>> receiver) {
        List<MethodContract.ExceptionalExit> exits = new ArrayList<>();
        pending.forEach((type, state) -> {
            Map<Integer, IntegralRange> bounds = new HashMap<>();
            for (int i = 0; i < parameters.size(); i++) {
                String name = parameters.get(i);
                FlowValue value = state.get(name);
                if (value != null && value.isBounded() && !assigned.contains(name)) {
                    bounds.put(i, value.range());
                }
            }
            exits.add(new MethodContract.ExceptionalExit(
                    type, Map.copyOf(bounds), state.heap.effects(), receiver.apply(state)));
        });
        return List.copyOf(exits);
    }

    public boolean empty() {
        return pending.isEmpty();
    }

    public FlowState take(CatchClause clause) {
        Type type = clause.getParameter().getType();
        FlowState caught = null;
        Iterator<Entry<String, FlowState>> entries = pending.entrySet().iterator();
        while (entries.hasNext()) {
            Entry<String, FlowState> entry = entries.next();
            String thrown = entry.getKey();
            boolean matches = type.isUnionType()
                    ? type.asUnionType().getElements().stream().anyMatch(t -> accepts(t, thrown))
                    : accepts(type, thrown);
            if (matches) {
                caught = FlowState.join(caught, entry.getValue());
                entries.remove();
            } else if (!RUNTIME.contains(thrown) && !hierarchy(type, thrown).contains("Throwable")) {
                // Для типов из проекта и throw переменной иерархия может быть неизвестна.
                caught = FlowState.join(caught, entry.getValue().copy());
            }
        }
        return caught;
    }

    private boolean accepts(Type type, String thrown) {
        String name = type.asClassOrInterfaceType().getNameAsString();
        Set<String> ancestors = hierarchy(type, thrown);
        if (ancestors.contains(name)) {
            return true;
        }
        if (ancestors.contains("Throwable")) {
            return false;
        }
        return name.equals(thrown)
                || name.equals("Throwable")
                || name.equals("Exception") && (RUNTIME.contains(thrown) || thrown.endsWith("Exception"))
                || name.equals("RuntimeException") && RUNTIME.contains(thrown)
                || name.equals("IllegalArgumentException") && thrown.equals("NumberFormatException")
                || name.equals("IndexOutOfBoundsException") && thrown.equals("ArrayIndexOutOfBoundsException");
    }

    private Set<String> hierarchy(Type usage, String thrown) {
        Set<String> chain = new HashSet<>();
        ProjectDeclarations project = ProjectDeclarations.of(usage);
        String current = thrown;
        while (!current.isEmpty() && chain.size() < 24 && chain.add(current)) {
            if (current.equals("Throwable")) {
                break;
            }
            if (current.equals("Exception") || current.equals("Error")) {
                current = "Throwable";
                continue;
            }
            if (current.equals("RuntimeException") || current.equals("IOException") || current.equals("SQLException")) {
                current = "Exception";
                continue;
            }
            if (current.equals("NumberFormatException")) {
                current = "IllegalArgumentException";
                continue;
            }
            if (current.equals("ArrayIndexOutOfBoundsException")) {
                current = "IndexOutOfBoundsException";
                continue;
            }
            if (RUNTIME.contains(current)) {
                current = "RuntimeException";
                continue;
            }
            TypeDeclaration<?> type = project.find(current, usage).orElse(null);
            if (!(type instanceof ClassOrInterfaceDeclaration c)
                    || c.getExtendedTypes().size() != 1) {
                break;
            }
            current = c.getExtendedTypes().get(0).getNameAsString();
        }
        return chain;
    }

    public FlowState merged() {
        FlowState result = null;
        for (FlowState state : pending.values()) {
            result = FlowState.join(result, state);
        }
        return result;
    }

    public void forward(ExceptionPaths outer, UnaryOperator<FlowState> finallyBlock) {
        pending.forEach((type, state) -> {
            FlowState after = finallyBlock == null ? state : finallyBlock.apply(state);
            if (after != null) {
                outer.add(type, after);
            }
        });
    }
}
