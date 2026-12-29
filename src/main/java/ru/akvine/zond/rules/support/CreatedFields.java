package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.Optional;

/** Аргумент конкретного new, который попадает в неизменяемое поле или компонент записи. */
public final class CreatedFields {
    private final ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());

    public static Optional<Parameter> component(MethodCallExpr call) {
        if (call.getScope().isEmpty() || !call.getArguments().isEmpty()
                || !(ConcreteReceiver.owner(call.getScope().get()).orElse(null) instanceof RecordDeclaration record)) {
            return Optional.empty();
        }
        String name = call.getNameAsString();
        if (DeclaredMembers.of(record).methods(name).stream().anyMatch(method -> method.getParameters().isEmpty())) {
            return Optional.empty();
        }
        return record.getParameters().stream().filter(member -> member.getNameAsString().equals(name)).findFirst();
    }

    public Expression componentValue(MethodCallExpr call, CallFrame frame) {
        Parameter member = component(call).orElse(null);
        if (member == null || !(member.getParentNode().orElse(null) instanceof RecordDeclaration record)) {
            return null;
        }
        return argument(call.getScope().orElseThrow(), record, member.getNameAsString(), frame);
    }

    public Expression argument(Expression receiver, TypeDeclaration<?> owner, String field, CallFrame frame) {
        Expression allocated = frame.definitions().source(receiver);
        if (!(allocated instanceof ObjectCreationExpr creation) || ConcreteReceiver.allocatedType(allocated) != owner) {
            return null;
        }
        Integer position = constructors.of(creation, owner).get(field);
        if (position == null || position < 0 || position >= creation.getArguments().size()) {
            return null;
        }
        return creation.getArgument(position);
    }
}
