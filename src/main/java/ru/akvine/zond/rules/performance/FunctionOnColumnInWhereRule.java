package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.support.JdbcLikePatterns;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Функция над колонкой в условии: WHERE LOWER(email) = ?, DATE(created_at) = ?. Обычный индекс хранит значения
 * колонки как есть, и для такого сравнения его может быть недостаточно. Если в миграциях
 * есть индекс по выражению (CREATE INDEX ... ON users (lower(email))), находки нет.
 */
@Component
public class FunctionOnColumnInWhereRule extends AbstractContextRule {
    private static final Pattern WHERE = Pattern.compile("(?i)\\bwhere\\b|<where>");
    // lower(u.email) = ..., date(created_at) between ..., cast(created as date) = ...
    private static final Pattern FUNCTION_ON_COLUMN = Pattern.compile(
            "(?i)\\b(lower|upper|trim|ltrim|rtrim|date|year|month|day|cast|to_char|to_date|trunc|date_format"
                    + "|substring|substr|left|right|abs|round)\\s*\\(\\s*"
                    + "([a-z_]\\w*(?:\\.[a-z_]\\w*)?)\\s*(?:,[^()]*)?(?:\\s+as\\s+\\w+(?:\\s*\\(\\s*\\d+\\s*\\))?)?\\)"
                    + "\\s*(=|<>|!=|<=|>=|<|>|\\blike\\b|\\bin\\b|\\bbetween\\b)");
    private static final String LIKE = "like";
    private static final String CAST = "cast";
    // '%x', concat('%', :x), lower(concat('%', ...)), %:x, %?
    private static final Pattern LEADING_WILDCARD = Pattern.compile(
            "(?i)\\s*((lower|upper)\\s*\\(\\s*)?('%|concat\\s*\\(\\s*'%'|%\\s*[:?])");
    // Ключевые слова и литералы, которые регулярное выражение может принять за колонку
    private static final Set<String> NOT_COLUMNS = Set.of("null", "true", "false", "current_date", "current_timestamp", "now");

    @Override
    public String code() {
        return RuleCodes.FUNCTION_ON_COLUMN_IN_WHERE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует запросы в коде и мапперах MyBatis и ищет функции над колонкой в условии WHERE"
                + " (LOWER(email) = ?), которые могут помешать поиску по индексу";
    }

    // Применимость индекса зависит также от статистики и выбранного плана выполнения.
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        QueryIndexLookup lookup = new QueryIndexLookup(context);
        List<Violation> violations = new ArrayList<>();
        for (QueryTexts.QueryText query : QueryTexts.of(context)) {
            findFunctionOnColumn(query, lookup).ifPresent(found -> violations.add(violation(
                    query.file(), query.line(),
                    "Функция '" + found + "' в условии может помешать поиску по обычному индексу колонки."
                            + " Проверьте план запроса. При необходимости сравнивайте колонку без функции"
                            + " или создайте индекс по выражению.")));
        }
        return violations.stream().distinct().toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public Optional<String> findFunctionOnColumn(QueryTexts.QueryText query, QueryIndexLookup lookup) {
        String text = query.text();
        String masked = SqlLexer.scan(text, false).text();
        Matcher where = WHERE.matcher(masked);
        if (!where.find()) {
            return Optional.empty();
        }
        Matcher matcher = FUNCTION_ON_COLUMN.matcher(masked).region(where.end(), masked.length());
        SqlTokens tokens = SqlTokens.parse(text);
        while (matcher.find()) {
            String function = matcher.group(1).toLowerCase(Locale.ROOT);
            String qualified = matcher.group(2).toLowerCase(Locale.ROOT);
            String column = qualified.substring(qualified.lastIndexOf('.') + 1);
            if (NOT_COLUMNS.contains(column) || !QueryIndexLookup.inWhere(tokens, matcher.start())
                    || isSubstringSearch(matcher, text, function)
                    || LIKE.equalsIgnoreCase(matcher.group(3)) && query.node()
                            .flatMap(node -> JdbcLikePatterns.leading(node, masked, matcher.end())).isPresent()) {
                continue;
            }
            Optional<QueryIndexLookup.Column> mapped = lookup.resolve(query, masked, tokens, matcher.group(2));
            if (mapped.isPresent() && masked.substring(matcher.end(2), matcher.start(3)).strip().equals(")")
                    && lookup.covers(query, mapped.get(), function)) {
                continue;
            }
            String target = mapped.map(value -> " [" + value.reference() + "]").orElse("");
            return Optional.of(matcher.group(1) + "(" + matcher.group(2) + ")" + target);
        }
        return Optional.empty();
    }

    // LOWER(name) LIKE '%x%', CAST(config AS text) LIKE ...: поиск подстроки индекс не использует и без функции,
    // о шаблоне с % в начале сообщает jr:234
    private boolean isSubstringSearch(Matcher matcher, String condition, String function) {
        if (!LIKE.equalsIgnoreCase(matcher.group(3))) {
            return false;
        }
        return CAST.equals(function)
                || LEADING_WILDCARD.matcher(condition).region(matcher.end(), condition.length()).lookingAt();
    }

}
