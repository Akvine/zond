package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.DeclaredMembers;

/**
 * Неизменяемые сведения о полях одного типа. Сводка, пробный проход и анализ места вызова
 * используют одни и те же объявления, но получают собственные ссылки и значения в куче.
 */
public final class FlowFields {
    public static final FlowFields EMPTY = new FlowFields(List.of());

    public record Field(
            String name,
            String type,
            boolean primitive,
            FlowValue value,
            boolean createsOwner,
            Sequence collection) {
        private FlowValue initialValue(boolean constructor) {
            // static final Registry INSTANCE = new Registry() ещё не присвоено внутри new Registry().
            return constructor && createsOwner ? FlowValue.unknown() : value;
        }
    }

    private final List<Field> declarations;
    private final Map<String, Field> byName;
    private final Map<String, Sequence> constants;

    public FlowFields(List<Field> fields) {
        declarations = List.copyOf(fields);
        Map<String, Field> names = new HashMap<>();
        Map<String, Sequence> collections = new HashMap<>();
        for (Field field : declarations) {
            names.put(field.name(), field);
            if (field.collection() != null) {
                collections.put(field.name(), field.collection());
            }
        }
        byName = Collections.unmodifiableMap(names);
        constants = Map.copyOf(collections);
    }

    public static Optional<FieldDeclaration> declaration(TypeDeclaration<?> owner, String name) {
        return DeclaredMembers.of(owner)
                .field(name)
                .flatMap(VariableDeclarator::getParentNode)
                .filter(FieldDeclaration.class::isInstance)
                .map(FieldDeclaration.class::cast);
    }

    public Set<String> names() {
        return byName.keySet();
    }

    public void initialize(
            FlowState state,
            boolean constructor,
            Map<String, String> declaredTypes,
            Map<String, String> primitiveTypes) {
        // Порядок объявления важен для неполного кода с повторяющимися именами.
        for (Field field : declarations) {
            String name = field.name();
            declaredTypes.put(name, field.type());
            if (field.primitive()) {
                primitiveTypes.put(name, field.type());
            } else {
                primitiveTypes.remove(name);
            }
            state.assign(name, field.initialValue(constructor));
            if (field.collection() != null) {
                state.heap.allocate(name, null, -1, field.collection());
            }
        }
    }

    /** Вызов своего метода мог изменить поля, поэтому возвращаемся к значениям на входе. */
    public void restore(FlowState state, boolean constructor) {
        byName.forEach((name, field) -> {
            state.assign(name, field.initialValue(constructor));
            Sequence fixed = constants.get(name);
            if (fixed != null) {
                state.heap.allocate(name, null, -1, fixed);
            }
        });
    }
}
