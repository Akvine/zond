package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.JdbcBatchBindings;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcTemplateBindings;
import ru.akvine.zond.rules.support.NamedBindingMismatch;
import ru.akvine.zond.rules.support.QueryBindingPath;
import ru.akvine.zond.rules.support.QueryParameters;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SpringJdbcParameters;
import ru.akvine.zond.rules.support.StatementBindings;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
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
            if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
                continue;
            }
            String method = call.getNameAsString();
            if (!DaoApi.accepts(method) && !method.equals("batchUpdate") && !method.equals("execute")) {
                continue;
            }
            api(call).ifPresent(api -> {
                QueryVariants engine = new QueryVariants();
                QueryFragments variants = engine.alternatives(call.getArgument(0));
                boolean counted = api == DaoApi.TEMPLATE && JdbcTemplateBindings.setter(call).isEmpty();
                int previous = violations.size();
                for (QueryFragments.Variant variant : variants.variants()) {
                    inspect(api, call, variant.text(), report, new QueryBindingPath(engine, variant),
                            mismatch -> violations.add(namedIssue(sourceFile, call, mismatch)));
                    if (counted && violations.size() > previous) {
                        // Разные размеры списка при одной пропущенной вставке дают одну ошибку.
                        break;
                    }
                }
            });
        }
        return violations.stream().distinct().toList();
    }

    private Optional<DaoApi> api(MethodCallExpr call) {
        if (call.getNameAsString().equals("execute")) {
            return DaoApi.namedExecution(call) ? Optional.of(DaoApi.NAMED_TEMPLATE) : Optional.empty();
        }
        if (!call.getNameAsString().equals("batchUpdate")) {
            return DaoApi.of(call);
        }
        if (call.getArguments().size() < 2 || call.getScope().filter(JdbcBatches::hasSpringContract).isEmpty()
                || JdbcBatchRows.empty(call)) {
            return Optional.empty();
        }
        return Optional.of(call.getScope().filter(JdbcBatches::isNamedTemplate).isPresent()
                ? DaoApi.NAMED_TEMPLATE : DaoApi.TEMPLATE);
    }

    public void inspect(DaoApi api, MethodCallExpr call, String sql, BiConsumer<Node, String> report,
                        QueryBindingPath reachable) {
        inspect(api, call, sql, report, reachable, mismatch -> report.accept(call, mismatch.message()));
    }

    private void inspect(DaoApi api, MethodCallExpr call, String sql, BiConsumer<Node, String> report,
                         QueryBindingPath reachable, Consumer<NamedBindingMismatch> namedReport) {
        Optional<QueryParameters> parsed = SpringJdbcParameters.parse(sql, api == DaoApi.NAMED_TEMPLATE);
        if (parsed.isEmpty()) {
            return;
        }
        QueryParameters parameters = parsed.get();
        for (QueryParameters.Token token : parameters.tokens()) {
            String key = token.value();
            if (api == DaoApi.NAMED_TEMPLATE && key.equals("?")) {
                boolean mixed = parameters.tokens().stream().anyMatch(marker -> marker.value().startsWith(":"));
                String problem = mixed ? "смешаны именованные параметры и позиции ?"
                        : "использован позиционный параметр ?";
                report.accept(call, "В NamedParameterJdbcTemplate " + problem
                        + ". Spring отклонит такой запрос. Используйте имена параметров.");
                return;
            }
            // SQL с одиночным ? перед JSON-ключом зависит от драйвера. Нумерацию угадывать нельзя.
            if (key.equals("?") && JSON_OPERATOR.matcher(sql).region(token.offset(), sql.length()).lookingAt()) {
                return;
            }
            // JDBC-драйверы по-разному трактуют :name и ?1. Переносимый вариант JDBC использует только ?.
            if ((api == DaoApi.PREPARED || api == DaoApi.TEMPLATE) && !key.equals("?")) {
                return;
            }
        }
        if (call.getNameAsString().equals("batchUpdate")) {
            new JdbcBatchBindings(call, parameters, reachable, report).check(api == DaoApi.NAMED_TEMPLATE);
            return;
        }
        switch (api) {
            case PREPARED, JPA -> new StatementBindings(parameters, api == DaoApi.PREPARED, report, reachable).check(call);
            case TEMPLATE -> JdbcTemplateBindings.positional(call, parameters, report, reachable);
            case NAMED_TEMPLATE -> NamedBindingMismatch.find(call, parameters, reachable).ifPresent(namedReport);
        }
    }

    private Violation namedIssue(SourceFile file, MethodCallExpr call, NamedBindingMismatch mismatch) {
        Violation issue = violation(file, call, mismatch.message());
        if (mismatch.certain()) {
            issue = issue.confirmedBySyntax("Текст SQL известен. В переданном наборе ключей нет обязательного имени.");
        }
        if (!explainPaths()) {
            return issue;
        }
        List<Violation.Step> steps = new ArrayList<>();
        Expression sql = JdbcBatchRows.initial(call.getArgument(0));
        if (sql.findCompilationUnit().orElse(null) == file.unit()) {
            int line = parameterLine(sql, mismatch.missing(), issue.line());
            steps.add(new Violation.Step(file.path(), line,
                    "В запросе требуется " + mismatch.missing(), 0));
        }
        mismatch.similarKey().filter(key -> key.findCompilationUnit().orElse(null) == file.unit())
                .flatMap(Node::getBegin)
                .ifPresent(position -> steps.add(new Violation.Step(file.path(), position.line,
                        "При привязке указано похожее имя", 0)));
        steps.add(new Violation.Step(file.path(), issue.line(), "Вызов без требуемого параметра", 0));
        return issue.withSteps(steps);
    }

    private int parameterLine(Expression sql, String name, int fallback) {
        int start = sql.getBegin().map(position -> position.line).orElse(fallback);
        if (!sql.isTextBlockLiteralExpr() || sql.asTextBlockLiteralExpr().getValue().contains("\\")) {
            return start;
        }
        // Текстовый блок начинается со следующей строки. Не учитываем маркеры в комментариях и литералах.
        String text = sql.asTextBlockLiteralExpr().asString();
        return SpringJdbcParameters.parse(text, true).stream().flatMap(query -> query.tokens().stream())
                .filter(token -> token.value().equals(name)).findFirst()
                .map(token -> start + 1 + (int) text.chars().limit(token.offset()).filter(c -> c == '\n').count())
                .orElse(start);
    }
}
