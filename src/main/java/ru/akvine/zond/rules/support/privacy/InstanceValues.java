package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;
import ru.akvine.zond.rules.support.privacy.LocalMutations.Write;
import ru.akvine.zond.rules.support.privacy.RenderProjection.Field;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/**
 * Восстанавливает значения полей только для конкретного локального выделения объекта.
 * Непрозрачный конструктор, неизвестная мутация или передача объекта наружу возвращают анализ к модели типа.
 */
public final class InstanceValues {
    private static final Set<String> ALL_FIELDS = Set.of("AllArgsConstructor", "Value");
    private static final int MAX_PARENTS = 8;
    private static final int MAX_FIELDS = 128;
    private static final int MAX_WRITES = 256;
    private final RenderedTypes types;
    private final DiagnosticPaths paths;
    private final RenderObservation observation;
    private final Map<String, Expression> initial = new HashMap<>();

    public InstanceValues(RenderedTypes types, DiagnosticPaths paths, RenderObservation observation) {
        this.types = types;
        this.paths = paths;
        this.observation = observation;
    }

    public record Slot(Field field, RenderProjection projection, List<RenderProjection> children) {
    }

    public Optional<PrivateValue> current(Expression receiver, Construction creation, String property,
                                          RenderFormat format, LocalMutations mutations) {
        List<Slot> slots = slots(creation, format);
        if (slots == null || !initialize(creation, slots)) {
            return Optional.empty();
        }
        List<Write> writes = MutationChains.normalize(mutations.before(receiver, observation.at()), receiver, creation.owner());
        if (writes.size() > MAX_WRITES) {
            return property == null ? Optional.of(types.summary(creation.owner(), format)) : Optional.empty();
        }
        PrivateValue result = SAFE;
        for (Slot slot : slots) {
            Field field = slot.field();
            RenderProjection projection = slot.projection();
            if (property != null) {
                if (!property.equals(field.member().name())) {
                    continue;
                }
                if (invokesCustomGetter(receiver, slot)) {
                    return Optional.empty();
                }
                return Optional.of(state(field, writes, receiver, true));
            }
            if (projection.visible(field, slot.children())) {
                PrivateValue value = state(field, writes, receiver, projection.expandsArray(field));
                // Как и у сводки типа, нейтральное поле не отменяет доказанное исключение других полей.
                if (value.disclosed()) {
                    result = result.or(types.memberStep(value, field, format));
                }
            }
        }
        return property == null ? Optional.of(result) : Optional.empty();
    }

    /** Конструктор предка может менять состояние произвольно. Для SuperBuilder известны и его поля. */
    public List<Slot> slots(Construction creation, RenderFormat format) {
        TypeDeclaration<?> current = creation.owner();
        List<Slot> slots = new ArrayList<>();
        List<RenderProjection> children = List.of();
        while (current != null) {
            RenderProjection projection = types.projection(current, format);
            if (children.size() >= MAX_PARENTS || children.contains(projection)) {
                return null;
            }
            for (Field field : projection.fields()) {
                if (instanceField(field)) {
                    slots.add(new Slot(field, projection, children));
                }
            }
            if (slots.size() > MAX_FIELDS) {
                return null;
            }
            if (!(current instanceof ClassOrInterfaceDeclaration type) || type.getExtendedTypes().isEmpty()) {
                return slots;
            }
            if (!creation.builder()) {
                return null;
            }
            List<RenderProjection> path = new ArrayList<>(children);
            path.add(projection);
            children = List.copyOf(path);
            current = types.shape(type.getExtendedTypes().get(0), Map.of()).declaration();
        }
        return null;
    }

    public boolean initialize(Construction creation, List<Slot> slots) {
        if (creation.builder()) {
            Set<String> names = new HashSet<>();
            for (Slot slot : slots) {
                Field field = slot.field();
                String name = field.member().name();
                if (!names.add(name)) {
                    return false;
                }
                if (field.annotations() instanceof FieldDeclaration declaration
                        && Construction.keepsInitializer(declaration)
                        && field.member().declaration() instanceof VariableDeclarator variable) {
                    variable.getInitializer().ifPresent(value -> initial.put(name, value));
                }
            }
            if (!names.containsAll(creation.writes().keySet())) {
                return false;
            }
        } else if (creation.constructor().getAnonymousClassBody().isPresent()
                || !initialize(creation.owner(), slots.stream().map(Slot::field).toList(), creation.constructor())) {
            return false;
        }
        initial.putAll(creation.writes());
        return true;
    }

    public static boolean instanceField(Field field) {
        return !(field.annotations() instanceof FieldDeclaration declaration && declaration.isStatic());
    }

    public static boolean invokesCustomGetter(Expression receiver, Slot slot) {
        if (!(receiver.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != receiver) {
            return false;
        }
        return slot.projection().getter(slot.field(), slot.children()).isPresent();
    }

    public boolean initialize(TypeDeclaration<?> owner, List<Field> fields, ObjectCreationExpr creation) {
        List<Expression> args = creation.getArguments();
        if (owner.getMembers().stream().anyMatch(member -> member.isCompactConstructorDeclaration()
                || member.isInitializerDeclaration() && !member.asInitializerDeclaration().isStatic())) {
            return false;
        }
        for (Field field : fields) {
            if (field.member().declaration() instanceof VariableDeclarator variable) {
                variable.getInitializer().ifPresent(value -> initial.put(field.member().name(), value));
            }
        }
        List<ConstructorDeclaration> constructors = owner.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == args.size()).toList();
        if (!constructors.isEmpty()) {
            return constructors.size() == 1 && simpleConstructor(constructors.getFirst(), args);
        }
        if (owner instanceof RecordDeclaration || RenderProjection.lombok(owner, ALL_FIELDS) && !args.isEmpty()) {
            if (fields.size() != args.size()) {
                return false;
            }
            for (int i = 0; i < fields.size(); i++) {
                initial.put(fields.get(i).member().name(), args.get(i));
            }
            return true;
        }
        return args.isEmpty() && owner.getConstructors().isEmpty();
    }

    public boolean simpleConstructor(ConstructorDeclaration constructor, List<Expression> arguments) {
        Map<String, Expression> parameters = new HashMap<>();
        for (int i = 0; i < arguments.size(); i++) {
            parameters.put(constructor.getParameter(i).getNameAsString(), arguments.get(i));
        }
        for (Statement statement : constructor.getBody().getStatements()) {
            AssignExpr assignment = assignment(statement);
            if (assignment == null) {
                return false;
            }
            String name = DiagnosticLabels.name(assignment.getTarget());
            Expression value = Nodes.unwrap(assignment.getValue());
            if (value.isNameExpr() && parameters.containsKey(value.asNameExpr().getNameAsString())) {
                initial.put(name, parameters.get(value.asNameExpr().getNameAsString()));
            } else if (value.isLiteralExpr()) {
                initial.put(name, value);
            } else {
                return false;
            }
        }
        return true;
    }

    public static AssignExpr assignment(Statement statement) {
        if (!statement.isExpressionStmt() || !(statement.asExpressionStmt().getExpression() instanceof AssignExpr assign)
                || assign.getOperator() != AssignExpr.Operator.ASSIGN) {
            return null;
        }
        Expression target = assign.getTarget();
        return target.isFieldAccessExpr() && target.asFieldAccessExpr().getScope().isThisExpr() ? assign : null;
    }

    public PrivateValue state(Field field, List<Write> writes, Expression receiver, boolean expandArray) {
        String name = field.member().name();
        PrivateValue value = written(field, initial.get(name), expandArray);
        for (Write write : writes) {
            if (write.escapes() && write.site().isAncestorOf(receiver)) {
                // Именно через этот вызов владелец и получил ссылку на вложенный объект.
                continue;
            }
            if (write.escapes() && !field.component()) {
                value = value.or(types.tagged(field)).indirect(true);
                continue;
            }
            if (!writesTo(write, name)) {
                continue;
            }
            if (write.site() instanceof MethodCallExpr call && !simpleSetter(call, field)) {
                return types.tagged(field);
            }
            boolean possible = write.conditional(observation.at());
            PrivateValue next = written(field, write.value(), expandArray);
            value = possible ? value.or(next).indirect(true) : next;
        }
        return value;
    }

    public static boolean writesTo(Write write, String name) {
        String operation = write.operation();
        return operation.startsWith(".") ? operation.substring(1).equals(name)
                : LocalMutations.setter(operation) && PropertyAccess.writtenProperty(operation).equals(name);
    }

    public static boolean simpleSetter(MethodCallExpr call, Field field) {
        List<MethodDeclaration> candidates = field.member().owner().getMethodsByName(call.getNameAsString());
        if (candidates.isEmpty()) {
            return call.getArguments().size() == 1;
        }
        MethodDeclaration method = candidates.getFirst();
        if (candidates.size() > 1 || method.getParameters().size() != 1 || method.getBody().isEmpty()
                || method.getBody().get().getStatements().size() != 1) {
            return false;
        }
        AssignExpr assign = assignment(method.getBody().get().getStatement(0));
        return assign != null && DiagnosticLabels.name(assign.getTarget()).equals(field.member().name())
                && assign.getValue().isNameExpr() && LocalTypes.findDeclaration(assign.getValue()).orElse(null)
                == method.getParameter(0);
    }

    public PrivateValue written(Field field, Expression input, boolean expandArray) {
        if (input == null || Nodes.unwrap(input).isNullLiteralExpr()
                || !expandArray && ContainerValues.arrayIdentity(input)) {
            return SAFE;
        }
        PrivateValue value = observation.element(input);
        if (!value.disclosed() && !value.safe()) {
            value = types.tagged(field);
        }
        return paths.through(value.indirect(false), input, "Установлено значение поля " + field.member().name());
    }
}
