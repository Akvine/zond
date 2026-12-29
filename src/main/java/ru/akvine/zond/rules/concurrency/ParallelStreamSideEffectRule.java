package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ParallelPipelines;
import ru.akvine.zond.rules.support.SharedCollections;
import ru.akvine.zond.rules.support.SharedLocks;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ParallelStreamSideEffectRule extends AbstractRule {
    private static final Set<String> SEQUENCES = Set.of("StringBuilder", "StringJoiner", "StringBuffer");

    @Override
    public String code() {
        return RuleCodes.PARALLEL_STREAM_SIDE_EFFECT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запись в обычную коллекцию из параллельного стрима";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ParallelPipelines.Pipeline pipeline : ParallelPipelines.of(sourceFile).pipelines()) {
            pipeline.callbacks().stream()
                    .filter(ParallelPipelines.Callback::concurrent)
                    .map(ParallelPipelines.Callback::action)
                    .map(this::findSharedCollection)
                    .flatMap(Optional::stream)
                    .findFirst()
                    .ifPresent(collection -> violations.add(violation(sourceFile, pipeline.mode(),
                            "Параллельный стрим пишет в '" + collection + "' из нескольких потоков: обычная"
                                    + " коллекция к этому не готова - элементы теряются, возможно"
                                    + " ArrayIndexOutOfBoundsException; собирайте результат через collect(...)")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    /**
     * @return коллекция, в которую пишет действие стрима, если она не рассчитана на несколько потоков
     */
    public Optional<String> findSharedCollection(Expression action) {
        if (action instanceof MethodReferenceExpr reference) {
            return shared(SharedCollections.root(reference), reference.getIdentifier(), action);
        }
        for (MethodCallExpr call : action.findAll(MethodCallExpr.class)) {
            String method = call.getNameAsString();
            boolean algorithm = SharedCollections.algorithm(call);
            if (!algorithm && !SharedCollections.writes(method) && !method.equals("append")
                    || ConstantValues.isUnreachable(call, action) || SharedLocks.serializes(call, action)) {
                continue;
            }
            Expression receiver = algorithm ? call.getArgument(0) : call.getScope().orElse(null);
            if (receiver != null) {
                Optional<String> value = shared(SharedCollections.root(receiver), algorithm ? "add" : method, action);
                if (value.isPresent()) {
                    return value;
                }
            }
        }
        return Optional.empty();
    }

    public Optional<String> shared(Node declared, String method, Expression action) {
        if (!(declared instanceof NodeWithSimpleName<?> name) || Nodes.isInside(declared, action)
                || CollectionKinds.isThreadSafeDeclaration(declared)) {
            return Optional.empty();
        }
        String type = CollectionKinds.implementation(declared).orElse("");
        boolean sequence = SEQUENCES.contains(type) && (method.equals("append") || method.equals("add"));
        boolean container = type.endsWith("List") || type.endsWith("Set") || type.endsWith("Queue")
                || type.endsWith("Deque") || type.endsWith("Map") || type.equals("Collection");
        if (sequence || container && SharedCollections.writes(method)) {
            return Optional.of(name.getNameAsString());
        }
        return Optional.empty();
    }
}
