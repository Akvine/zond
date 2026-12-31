package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.QueryAnalysis.Selection;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.ArrayList;
import java.util.List;

@Component
public final class UnboundedDaoResultRule extends SelectionRule {
    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_DAO_RESULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет материализацию выборки без фильтра и ограничения строк в DAO";
    }

    @Override
    public List<Violation> inspect(SourceFile source, List<Selection> selections) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : selections) {
            if (!selection.all() || selection.findAll() || selection.read().terminal() != null) {
                continue;
            }
            String message = "Вызов " + selection.call().getNameAsString()
                    + " собирает в памяти результат запроса без видимого фильтра и ограничения строк."
                    + " Если объём данных растёт, рассмотрите отбор в запросе, страницы или обработку курсором."
                    + " Размер порции драйвера сам по себе не ограничивает итоговую коллекцию.";
            Violation risk = violation(source, selection.call().getName(), message);
            if (CodeContexts.isStartup(selection.call()) || preparedIndex(selection)) {
                risk = risk.withConfidence(Confidence.SUSPICION);
            }
            findings.add(selection.describe(risk, selection.call().getName(), explainPaths()));
        }
        return findings;
    }

    /** Однократная подготовка индекса может быть сознательной заменой отдельных запросов в цикле. */
    public boolean preparedIndex(Selection selection) {
        if (Loops.isRepeated(selection.call())) {
            return false;
        }
        MethodCallExpr stream = StreamDemand.nextCall(selection.call());
        MethodCallExpr terminal = stream == null ? null : StreamDemand.nextCall(stream);
        return stream != null && Evidence.named(stream, "stream", "parallelStream")
                && terminal != null && terminal.getNameAsString().equals("collect")
                && terminal.getArguments().size() == 1
                && terminal.getArgument(0) instanceof MethodCallExpr factory
                && Evidence.named(factory, "toMap", "toUnmodifiableMap", "groupingBy", "toConcurrentMap");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
