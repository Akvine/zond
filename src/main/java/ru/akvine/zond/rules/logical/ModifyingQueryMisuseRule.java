package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SqlLexer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class ModifyingQueryMisuseRule extends AbstractRule {
    private static final String MODIFYING = "Modifying";
    private static final Pattern COMMAND = Pattern.compile(
            "(?i)(?<![:.\\w])(?:with|select|from|update|delete|insert|merge|returning|output(?=\\s+(?:inserted|deleted)\\.))\\b|[()]");
    private static final Set<String> CHANGES = Set.of("update", "delete", "insert", "merge");

    // Изменяющий запрос возвращает число затронутых строк либо ничего
    private static final Set<String> ALLOWED_RESULT_TYPES = Set.of("void", "Void", "int", "Integer", "long", "Long");
    public record Operation(String verb, boolean returnsRows) {
    }

    @Override
    public String code() {
        return RuleCodes.MODIFYING_QUERY_MISUSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет изменяющие @Query без @Modifying и @Modifying с недопустимым типом результата";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            Optional<String> query = Queries.find(method).flatMap(Queries::text).map(SqlLexer::mask);
            if (query.isEmpty()) {
                continue;
            }
            Operation operation = command(query.get());
            String command = operation.verb();
            boolean changes = CHANGES.contains(command);
            boolean modifying = Annotations.has(method, MODIFYING);
            String name = method.getNameAsString();
            if (changes && operation.returnsRows()) {
                continue;
            }

            if (changes && !modifying) {
                violations.add(violation(sourceFile, method,
                        "Запрос метода '" + name + "' меняет данные, а @Modifying на нем нет: Spring Data выполнит"
                                + " его как выборку и упадет с ошибкой; добавьте @Modifying"));
            } else if (modifying && (command.equals("select") || command.equals("from"))) {
                violations.add(violation(sourceFile, method,
                        "Метод '" + name + "' выполняет выборку с @Modifying. Spring Data вызовет executeUpdate()"
                                + " вместо чтения результата. Уберите @Modifying"));
            } else if (modifying && !ALLOWED_RESULT_TYPES.contains(LocalTypes.typeName(method.getType()))) {
                // Без @Query (deleteByStatus) Spring строит удаление сам, и тип результата может быть любым
                violations.add(violation(sourceFile, method,
                        "@Modifying-метод '" + name + "' возвращает " + method.getType() + ": изменяющий запрос"
                                + " возвращает только число затронутых строк (int, long) либо ничего - с другим типом"
                                + " вызов метода упадет"));
            }
        }
        return violations;
    }

    // В WITH ... AS (SELECT ...) UPDATE ... команду определяет внешний оператор.
    public Operation command(String text) {
        Matcher words = COMMAND.matcher(text);
        if (!words.find() || !text.substring(0, words.start()).isBlank()) {
            return new Operation("", false);
        }
        String verb = words.group().toLowerCase(Locale.ROOT);
        int depth = 0;
        while (words.find()) {
            String keyword = words.group().toLowerCase(Locale.ROOT);
            switch (keyword) {
                case "(" -> depth++;
                case ")" -> depth--;
                case "returning", "output" -> {
                    if (depth == 0) {
                        return new Operation(verb, true);
                    }
                }
                default -> {
                    if (depth == 0 && verb.equals("with")) {
                        verb = keyword;
                    }
                }
            }
        }
        return new Operation(verb, false);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
