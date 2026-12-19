package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.JdbcTemplateBindings;
import ru.akvine.zond.rules.support.QueryBindingPath;
import ru.akvine.zond.rules.support.QueryParameters;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.StatementBindings;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Сопоставляет параметры известного запроса с фактическими вызовами JDBC, Spring JDBC и JPA. */
@Component
public class DaoQueryParameterMismatchRule extends AbstractRule {
    private static final Pattern JSON_OPERATOR = Pattern.compile("\\?\\s*(?:'|\\?|:(?!:)|\\$)");

    @Override
    public String code() {
        return RuleCodes.DAO_QUERY_PARAMETER_MISMATCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет номера, имена и количество переданных параметров в PreparedStatement, JdbcTemplate, "
                + "NamedParameterJdbcTemplate и запросах JPA/Hibernate";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        BiConsumer<Node, String> report = (node, problem) -> violations.add(violation(sourceFile, node, problem));
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty() || call.getScope().isEmpty() || !DaoApi.accepts(call.getNameAsString())) {
                continue;
            }
            DaoApi.of(call).ifPresent(api -> {
                QueryVariants engine = new QueryVariants();
                QueryFragments variants = engine.alternatives(call.getArgument(0));
                boolean counted = api == DaoApi.TEMPLATE && JdbcTemplateBindings.setter(call).isEmpty();
                int previous = violations.size();
                for (QueryFragments.Variant variant : variants.variants()) {
                    inspect(api, call, variant.text(), report, new QueryBindingPath(engine, variant));
                    if (counted && violations.size() > previous) {
                        // Разные размеры списка при одной пропущенной вставке дают одну ошибку.
                        break;
                    }
                }
            });
        }
        return violations.stream().distinct().toList();
    }

    public void inspect(DaoApi api, MethodCallExpr call, String sql, BiConsumer<Node, String> report,
                        QueryBindingPath reachable) {
        SqlLexer.Result masked = SqlLexer.scan(sql, false);
        if (!masked.complete()) {
            return;
        }
        QueryParameters parameters = QueryParameters.fromMasked(masked.text());
        for (QueryParameters.Token token : parameters.tokens()) {
            String key = token.value();
            // SQL с одиночным ? перед JSON-ключом зависит от драйвера. Нумерацию угадывать нельзя.
            if (key.equals("?") && JSON_OPERATOR.matcher(sql).region(token.offset(), sql.length()).lookingAt()) {
                return;
            }
            // JDBC-драйверы по-разному трактуют :name и ?1. Переносимый вариант JDBC использует только ?.
            if ((api == DaoApi.PREPARED || api == DaoApi.TEMPLATE) && !key.equals("?")) {
                return;
            }
        }
        switch (api) {
            case PREPARED, JPA -> new StatementBindings(parameters, api == DaoApi.PREPARED, report, reachable).check(call);
            case TEMPLATE -> JdbcTemplateBindings.positional(call, parameters, report, reachable);
            case NAMED_TEMPLATE -> JdbcTemplateBindings.named(call, parameters, report, reachable);
        }
    }

}
