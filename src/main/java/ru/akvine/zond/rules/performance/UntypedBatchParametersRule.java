package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JdbcBatchEnvironment;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.JdbcBatchTyping;
import ru.akvine.zond.rules.support.JdbcBatches;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Оценивает стоимость определения типов при передаче NULL в Spring JDBC. */
@Component
public class UntypedBatchParametersRule extends AbstractContextRule {
    private static final String NAMED_ADVICE = "передавайте типы - MapSqlParameterSource.addValue(имя, значение, тип)";
    private static final String POSITIONAL_ADVICE = "передавайте типы - batchUpdate(sql, batchArgs, argTypes)";

    @Override
    public String code() {
        return RuleCodes.UNTYPED_BATCH_PARAMETERS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет batchUpdate со значениями без типов SQL (Map[], List<Object[]>,"
                + " MapSqlParameterSource без типа), где Spring может запросить тип NULL у драйвера";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            if (TestPaths.isTest(source.path())) {
                continue;
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!JdbcBatches.isBatchUpdate(call) || call.getArguments().size() < 2 || JdbcBatchRows.empty(call)) {
                    continue;
                }
                JdbcBatchEnvironment.Metadata metadata = JdbcBatchEnvironment.of(context).metadata(source.path());
                if (metadata.ignored()) {
                    continue;
                }
                findAdvice(call).ifPresent(advice -> {
                    Violation violation = violation(source.path(), line(call),
                            "'" + call.getScope().get() + ".batchUpdate(...)' получает значения без типов SQL:"
                                    + " при передаче NULL Spring может запрашивать тип у драйвера через"
                                    + " ParameterMetaData.getParameterType. Стоимость зависит от версии Spring"
                                    + " и драйвера. Если эти обращения замедляют запись, " + advice);
                    // Версия Spring в файлах сборки не названа - действует ли обход, по проекту не видно
                    violations.add(metadata.versionKnown() ? violation : violation.withConfidence(Confidence.SUSPICION));
                });
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    /**
     * @return как передать типы, если значения пакета уходят без них
     */
    private Optional<String> findAdvice(MethodCallExpr call) {
        JdbcBatchTyping typing = new JdbcBatchTyping(call);
        if (!typing.needsTypes()) {
            return Optional.empty();
        }
        return Optional.of(typing.named() ? NAMED_ADVICE : POSITIONAL_ADVICE);
    }

    private int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(1);
    }
}
