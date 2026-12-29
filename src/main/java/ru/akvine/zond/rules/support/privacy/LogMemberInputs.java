package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConcreteReceiver;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.PersistenceAccessors.Access;
import ru.akvine.zond.rules.support.PersistenceAccessors.Action;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Проекция на поле конкретного DTO. Изменяемый объект читается в месте вызова геттера. */
public final class LogMemberInputs {
    private static final int MAX_WRITES = 64;
    private final LocalMutations mutations = new LocalMutations();
    private final PersistenceAccessors effects = new PersistenceAccessors();
    private final ConstructorFields constructors = new ConstructorFields(effects);
    private final LogParameterField projections = new LogParameterField(effects);

    public Optional<List<Expression>> argument(MethodDeclaration target, int index, MethodCallExpr call) {
        if (index >= call.getArguments().size() || index >= target.getParameters().size()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getArgument(index));
        if (!(LocalTypes.initialExpression(scope) instanceof ObjectCreationExpr creation)) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = ConcreteReceiver.allocatedType(creation);
        if (owner == null) {
            return Optional.empty();
        }
        return projections.find(target.getParameter(index), owner)
                .flatMap(field -> inputs(scope, call, creation, owner, field));
    }

    public Optional<List<Expression>> read(MethodCallExpr getter) {
        if (!getter.getArguments().isEmpty() || getter.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(getter.getScope().get());
        if (!(LocalTypes.initialExpression(scope) instanceof ObjectCreationExpr creation)) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = ConcreteReceiver.allocatedType(creation);
        if (owner == null) {
            return Optional.empty();
        }
        return effects.resolve(getter, owner).filter(effect -> effect.action() == Action.READ)
                .flatMap(effect -> inputs(scope, getter, creation, owner, effect.field()));
    }

    public Optional<List<Expression>> field(Expression scope, Expression site, String name) {
        if (!(LocalTypes.initialExpression(scope) instanceof ObjectCreationExpr creation)) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = ConcreteReceiver.allocatedType(creation);
        if (owner == null || DeclaredMembers.of(owner).field(name).isEmpty()) {
            return Optional.empty();
        }
        return inputs(scope, site, creation, owner, name);
    }

    public Optional<List<Expression>> inputs(Expression scope, Expression site, ObjectCreationExpr creation,
                                              TypeDeclaration<?> owner, String name) {
        List<LocalMutations.Write> writes = fixedValue(owner, name) ? List.of() : mutations.before(scope, site);
        if (writes.size() > MAX_WRITES) {
            return Optional.empty();
        }
        List<Expression> possible = new ArrayList<>();
        for (LocalMutations.Write write : writes.reversed()) {
            if (write.escapes()) {
                return Optional.empty();
            }
            if (write.site() instanceof MethodCallExpr call) {
                Access effect = effects.resolve(call, owner).orElse(null);
                if (effect == null || effect.action() != Action.WRITE || call.getArguments().size() != 1) {
                    return Optional.empty();
                }
                if (!effect.field().equals(name)) {
                    continue;
                }
            } else if (write.site() instanceof AssignExpr assignment) {
                if (!write.operation().equals("." + name)) {
                    continue;
                }
                if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                    return Optional.empty();
                }
            } else {
                return Optional.empty();
            }
            possible.add(write.value());
            if (!write.conditional(site)) {
                return Optional.of(List.copyOf(possible));
            }
        }
        Integer index = constructors.of(creation, owner).get(name);
        if (index == null && !possible.isEmpty() && creation.getArguments().isEmpty()
                && owner.getConstructors().isEmpty() && owner.getMembers().stream().noneMatch(member -> member.isInitializerDeclaration())
                && DeclaredMembers.of(owner).field(name).filter(field -> field.getInitializer().isEmpty()).isPresent()) {
            return Optional.of(List.copyOf(possible));
        }
        if (index == null || index < 0 || index >= creation.getArguments().size()) {
            return Optional.empty();
        }
        possible.add(creation.getArgument(index));
        return Optional.of(List.copyOf(possible));
    }

    /** Передача DTO другому коду не изменяет ранее присвоенное final String или примитив. */
    public static boolean fixedValue(TypeDeclaration<?> owner, String name) {
        if (owner instanceof RecordDeclaration record) {
            return record.getParameters().stream().anyMatch(component ->
                    component.getNameAsString().equals(name) && immutable(component.getType()));
        }
        return DeclaredMembers.of(owner).field(name).filter(field -> immutable(field.getType()))
                .filter(field -> field.getParentNode().orElse(null) instanceof FieldDeclaration declaration
                        && declaration.isFinal()).isPresent();
    }

    public static boolean immutable(Type type) {
        return type.isPrimitiveType() || LibraryTypes.compatible(type, "java.lang.String");
    }
}
