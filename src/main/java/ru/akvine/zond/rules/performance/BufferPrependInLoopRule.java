package ru.akvine.zond.rules.performance;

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
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class BufferPrependInLoopRule extends AbstractRule {
    private static final Set<String> BUFFERS = Set.of("StringBuilder", "StringBuffer");
    private static final Set<String> SEQUENCES = Set.of("String", "StringBuilder", "StringBuffer", "CharSequence");
    private static final Set<String> APPENDS = Set.of("append", "appendCodePoint");
    private static final Set<String> FLUENT = Set.of("append", "appendCodePoint", "insert", "reverse");
    private static final Set<String> TRUNCATIONS = Set.of("delete", "deleteCharAt", "replace", "setLength");

    @Override
    public String code() {
        return RuleCodes.BUFFER_PREPEND_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторную вставку в начало растущего StringBuilder или StringBuffer";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!isPrepend(call)) {
                continue;
            }
            Expression buffer = receiver(call, APPENDS);
            if (buffer != null && LibraryTypes.matches(buffer, BUFFERS)
                    && AccumulatorLoop.find(call, buffer).filter(loop -> grows(loop, call)).isPresent()) {
                violations.add(violation(sourceFile, call.getName(),
                        "Вставка в начало '" + Nodes.text(buffer) + "' сдвигает весь накопленный текст."
                                + " При N вставках одинаковой длины это O(N²). Соберите фрагменты в ArrayDeque"
                                + " через addFirst и соедините их один раз, сохраняя порядок символов в каждом фрагменте"));
            }
        }
        return violations;
    }

    private boolean isPrepend(MethodCallExpr call) {
        int arguments = call.getArguments().size();
        if (!call.getNameAsString().equals("insert") || arguments != 2 && arguments != 4
                || IterationBounds.nonNegative(call.getArgument(0)) != 0
                || ConstantValues.evaluate(call.getArgument(1)).filter(""::equals).isPresent()) {
            return false;
        }
        if (arguments == 2) {
            return !AccumulatorLoop.isKnownEmpty(call.getArgument(1));
        }
        // У char[] последний аргумент задаёт число символов, у CharSequence это конечная позиция.
        long end = IterationBounds.nonNegative(call.getArgument(3));
        if (end <= 0) {
            return end != 0;
        }
        return end != IterationBounds.nonNegative(call.getArgument(2))
                || !LibraryTypes.matches(call.getArgument(1), SEQUENCES);
    }

    private boolean grows(AccumulatorLoop loop, MethodCallExpr call) {
        Expression text = Nodes.unwrap(call.getArgument(1));
        if (call.getArguments().size() == 2 && (loop.refersTo(text)
                || text instanceof MethodCallExpr value && value.getNameAsString().equals("toString")
                && loop.isReceiver(value))) {
            return false;
        }
        return !loop.hasCall(TRUNCATIONS, reset -> {
            Expression target = receiver(reset, FLUENT);
            return target != null && loop.refersTo(target);
        });
    }

    // append возвращает сам буфер. Две вставки в одной цепочке достаточно отметить один раз.
    private Expression receiver(MethodCallExpr call, Set<String> fluentMethods) {
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        while (receiver instanceof MethodCallExpr step && fluentMethods.contains(step.getNameAsString())) {
            receiver = step.getScope().map(Nodes::unwrap).orElse(null);
        }
        return receiver;
    }
}
