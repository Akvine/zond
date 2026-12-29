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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/**
 * Восстанавливает значения полей только для конкретного локального выделения объекта.
 * Непрозрачный конструктор, неизвестная мутация или передача объекта наружу возвращают анализ к модели типа.
 */
public final class InstanceValues {
    private static final Set<String> ALL_FIELDS = Set.of("AllArgsConstructor", "Value");
    private static final int MAX_FIELDS = 128;
    private static final int MAX_WRITES = 256;
    private final RenderedTypes types;
    private final DiagnosticPaths paths;
    private final Function<Expression, PrivateValue> evaluator;
    private final Map<String, Expression> initial = new HashMap<>();

    public InstanceValues(RenderedTypes types, DiagnosticPaths paths, Function<Expression, PrivateValue> evaluator) {
        this.types = types;
        this.paths = paths;
        this.evaluator = evaluator;
    }

    public Optional<PrivateValue> current(Expression receiver, ObjectCreationExpr creation, TypeDeclaration<?> owner,
                                          String property, RenderFormat format, LocalMutations mutations) {
        if (creation.getAnonymousClassBody().isPresent() || owner instanceof ClassOrInterfaceDeclaration type
                && !type.getExtendedTypes().isEmpty()) {
            return Optional.empty();
        }
        RenderProjection projection = types.projection(owner, format);
        List<Field> fields = projection.fields().stream().filter(InstanceValues::instanceField).toList();
        if (fields.size() > MAX_FIELDS || !initialize(owner, fields, creation)) {
            return Optional.empty();
        }
        List<Write> writes = mutations.before(receiver, receiver);
        if (writes.size() > MAX_WRITES) {
            return property == null ? Optional.of(types.summary(owner, format)) : Optional.empty();
        }
        PrivateValue result = SAFE;
        for (Field field : fields) {
            if (property != null) {
                if (!property.equals(field.member().name())) {
                    continue;
                }
                if (invokesCustomGetter(receiver, projection, field)) {
                    return Optional.empty();
                }
                return Optional.of(state(field, writes, receiver));
            }
            if (projection.visible(field)) {
                PrivateValue value = state(field, writes, receiver);
                result = result.or(types.memberStep(value, field, format));
            }
        }
        return property == null ? Optional.of(result) : Optional.empty();
    }

    public static boolean instanceField(Field field) {
        return !(field.annotations() instanceof FieldDeclaration declaration && declaration.isStatic());
    }

    public static boolean invokesCustomGetter(Expression receiver, RenderProjection projection, Field field) {
        if (!(receiver.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != receiver) {
            return false;
        }
        return projection.getter(field).isPresent();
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

    public PrivateValue state(Field field, List<Write> writes, Expression receiver) {
        String name = field.member().name();
        PrivateValue value = written(field, initial.get(name));
        for (Write write : writes) {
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
            boolean possible = write.conditional(receiver);
            PrivateValue next = written(field, write.value());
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

    public PrivateValue written(Field field, Expression input) {
        if (input == null || Nodes.unwrap(input).isNullLiteralExpr()) {
            return SAFE;
        }
        PrivateValue value = evaluator.apply(input);
        if (!value.disclosed() && !value.safe()) {
            value = types.tagged(field);
        }
        return paths.through(value.indirect(false), input, "Установлено значение поля " + field.member().name());
    }
}
