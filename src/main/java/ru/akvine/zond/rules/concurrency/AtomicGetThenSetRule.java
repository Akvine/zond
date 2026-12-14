package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.SharedState;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class AtomicGetThenSetRule extends AbstractRule {
    private static final Set<String> WRITES = Set.of("set", "setRelease", "setPlain", "setOpaque", "lazySet", "getAndSet");
    private static final Set<String> READS = Set.of("get", "getAcquire", "getPlain", "getOpaque");
    private static final Set<String> TYPES = Set.of("AtomicInteger", "AtomicLong", "AtomicBoolean", "AtomicReference");

    @Override
    public String code() {
        return RuleCodes.ATOMIC_GET_THEN_SET_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет set(get() + ...) у Atomic-переменных вместо атомарной операции";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> WRITES.contains(call.getNameAsString()) && call.getArguments().size() == 1)
                .filter(call -> call.getScope().filter(scope -> LocalTypes.typeOf(scope).filter(TYPES::contains).isPresent()
                        && readsSameVariable(call, scope) && !SharedState.confined(scope)).isPresent())
                .map(call -> violation(sourceFile, call,
                        "Между чтением и записью в '" + call + "' другой поток может изменить значение."
                                + " Используйте одну атомарную операцию, например compareAndSet() или updateAndGet()."))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    public boolean readsSameVariable(MethodCallExpr set, Expression scope) {
        Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return reads(set.getArgument(0), set, scope, visited);
    }

    public boolean reads(Expression value, MethodCallExpr write, Expression scope, Set<Node> visited) {
        if (value.isLambdaExpr() || value.isMethodReferenceExpr() || visited.size() >= 128 || !visited.add(value)) {
            return false;
        }
        if (value instanceof MethodCallExpr call && READS.contains(call.getNameAsString()) && call.getArguments().isEmpty()
                && call.getScope().filter(read -> SharedState.sameObject(read, scope)).isPresent()) {
            return !SharedState.protectedTogether(call, write);
        }
        if (value.isNameExpr() && LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator v
                && !(v.getParentNode().orElse(null) instanceof FieldDeclaration) && !ConstantValues.isReassigned(v)) {
            return v.getInitializer().filter(init -> reads(init, write, scope, visited)).isPresent();
        }
        for (Node node : value.getChildNodes()) {
            if (node instanceof Expression child && reads(child, write, scope, visited)) {
                return true;
            }
        }
        return false;
    }
}
