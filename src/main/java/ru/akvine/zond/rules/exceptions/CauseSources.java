package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.exceptions.ExceptionCauses.Value;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ContainerTrace;
import ru.akvine.zond.rules.support.CreatedFields;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.ElementHistory;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.text.StringElements;

import java.util.Map;
import java.util.Set;

import static ru.akvine.zond.rules.exceptions.ExceptionCauses.ABSENT;
import static ru.akvine.zond.rules.exceptions.ExceptionCauses.UNKNOWN;

/** Операции, возвращающие ту же ссылку на исключение. Текст сообщения не становится причиной. */
public final class CauseSources {
    private static final Set<String> OPTIONAL_READS = Set.of("get", "orElseThrow", "orElse", "orElseGet");
    private static final Set<String> COLLECTION_READS = Set.of("get", "getFirst", "getLast", "getOrDefault");
    private final ExceptionCauses causes;
    private final CauseCallbacks callbacks;
    private final CreatedFields created = new CreatedFields();
    private final PersistenceAccessors accessors = new PersistenceAccessors();
    private final ElementHistory history = new ElementHistory();

    public CauseSources(ExceptionCauses causes) {
        this.causes = causes;
        this.callbacks = new CauseCallbacks(causes);
    }

    /** null означает отсутствие контракта, UNKNOWN означает неопределённое значение известной операции. */
    public Value method(MethodCallExpr call, Map<String, Value> bindings, CallFrame frame, int depth) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (name.equals("requireNonNull") && count >= 1 && count <= 2 && LibrarySymbols.on(call, "java.util.Objects")) {
            return causes.value(call.getArgument(0), bindings, depth - 1);
        }
        if (name.equals("requireNonNullElseGet") && count == 2 && LibrarySymbols.on(call, "java.util.Objects")) {
            Value input = causes.value(call.getArgument(0), bindings, depth - 1);
            return input == ABSENT ? callbacks.supply(call.getArgument(1), bindings, depth) : input;
        }
        if (name.equals("requireNonNullElse") && count == 2 && LibrarySymbols.on(call, "java.util.Objects")) {
            Value input = causes.value(call.getArgument(0), bindings, depth - 1);
            return input == ABSENT ? causes.value(call.getArgument(1), bindings, depth - 1) : input;
        }
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = LocalTypes.initialExpression(call.getScope().get());
        if (name.equals("cast") && count == 1 && receiver.isClassExpr()) {
            return causes.value(call.getArgument(0), bindings, depth - 1);
        }
        if (OPTIONAL_READS.contains(name) && receiver instanceof MethodCallExpr factory
                && LibrarySymbols.on(factory, "java.util.Optional")) {
            Value value = optional(factory, bindings, frame, depth);
            if (value == ABSENT && name.equals("orElse") && count == 1) {
                return causes.value(call.getArgument(0), bindings, depth - 1);
            }
            if (value == ABSENT && name.equals("orElseGet") && count == 1) {
                return callbacks.supply(call.getArgument(0), bindings, depth);
            }
            return value;
        }
        if (COLLECTION_READS.contains(name)) {
            Value result = element(call, bindings, frame, depth);
            if (result != UNKNOWN) {
                return result;
            }
        }
        if (count == 0 && receiver instanceof ObjectCreationExpr) {
            Expression argument = constructorArgument(call, frame);
            if (argument != null) {
                return captured(argument, bindings, frame, depth);
            }
        }
        return callbacks.invoke(call, receiver, bindings, frame, depth);
    }

    /** Переприсваивание локальной переменной после записи в контейнер не меняет его содержимого. */
    public Value captured(Expression argument, Map<String, Value> bindings, CallFrame frame, int depth) {
        Expression reference = LocalTypes.aliasReference(argument);
        if (!reference.isNameExpr() || LocalTypes.findDeclaration(reference).filter(ConstantValues::isReassigned).isEmpty()) {
            return causes.value(argument, bindings, depth - 1);
        }
        Expression snapshot = frame.definitions().source(reference);
        if (snapshot == reference) {
            return UNKNOWN;
        }
        Value prior = causes.value(snapshot, bindings, depth - 1);
        if (prior.allocation() != null) {
            for (Value current : bindings.values()) {
                if (prior.allocation().equals(current.allocation())) {
                    return current;
                }
            }
        }
        return prior;
    }

    public Value optional(MethodCallExpr factory, Map<String, Value> bindings, CallFrame frame, int depth) {
        String method = factory.getNameAsString();
        if (method.equals("empty") && factory.getArguments().isEmpty()) {
            return ABSENT;
        }
        if ((method.equals("of") || method.equals("ofNullable")) && factory.getArguments().size() == 1) {
            return captured(factory.getArgument(0), bindings, frame, depth);
        }
        return UNKNOWN;
    }

    public Value element(Expression read, Map<String, Value> bindings, CallFrame frame, int depth) {
        Expression source = ContainerTrace.element(read, frame, history);
        if (source == null) {
            source = read instanceof ArrayAccessExpr access ? StringElements.element(access, frame.facts())
                    : StringElements.element(read.asMethodCallExpr(), frame.facts());
        }
        return source == null ? UNKNOWN : captured(source, bindings, frame, depth);
    }

    public Expression constructorArgument(MethodCallExpr call, CallFrame frame) {
        Expression component = created.componentValue(call, frame);
        if (component != null) {
            return component;
        }
        MethodDeclaration method = CallFrame.target(call);
        if (method == null || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
            return null;
        }
        PersistenceAccessors.Access access = accessors.find(method).orElse(null);
        if (access == null || access.action() != PersistenceAccessors.Action.READ
                || DeclaredMembers.of(type).field(access.field()).flatMap(field -> field.getParentNode())
                .filter(node -> node instanceof FieldDeclaration field && field.isFinal()).isEmpty()) {
            return null;
        }
        return created.argument(call.getScope().orElseThrow(), type, access.field(), frame);
    }

    public boolean initializes(ObjectCreationExpr creation, Map<String, Value> bindings, int depth) {
        if (creation.getAnonymousClassBody().isEmpty()) {
            return false;
        }
        for (InitializerDeclaration block : creation.getAnonymousClassBody().get().stream()
                .filter(InitializerDeclaration.class::isInstance).map(InitializerDeclaration.class::cast).toList()) {
            if (block.isStatic()) {
                continue;
            }
            for (Statement step : block.getBody().getStatements()) {
                if (step.isExpressionStmt() && Nodes.unwrap(step.asExpressionStmt().getExpression()) instanceof MethodCallExpr call
                        && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())
                        && (call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed"))
                        && call.getArguments().size() == 1 && causes.value(call.getArgument(0), bindings, depth - 1).saved()) {
                    return true;
                }
            }
        }
        return false;
    }
}
