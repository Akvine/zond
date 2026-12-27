package ru.akvine.zond.rules.logical;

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
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.PatternFlags;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Component
public class RegexMetacharacterLiteralRule extends AbstractRule {
    private static final int MAX_PATTERN_LENGTH = 1024;
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final Map<String, String> CONSEQUENCES = Map.of(
            ".", "точка означает любой символ",
            "|", "пустая альтернатива даёт совпадение между каждой парой символов",
            "$", "знак доллара означает конец строки",
            "^", "знак ^ означает начало строки");

    @Override
    public String code() {
        return RuleCodes.REGEX_METACHARACTER_LITERAL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет синтаксические ошибки в постоянных регулярных выражениях и одиночные спецсимволы вместо текста";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!acceptsRegex(call)) {
                continue;
            }
            Expression argument = call.getArgument(0);
            ConstantValues.evaluate(argument).filter(String.class::isInstance).map(String.class::cast)
                    .flatMap(regex -> problem(call, regex))
                    .ifPresent(message -> violations.add(violation(sourceFile, call, message)));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Двухаргументный Pattern.compile может принимать LITERAL, COMMENTS и другие
    // флаги, меняющие синтаксис. Не переносим на него семантику перегрузки без флагов.
    public boolean acceptsRegex(MethodCallExpr call) {
        int arity = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "compile" -> (arity == 1 || arity == 2) && JavaApiTypes.staticOwner(call, PATTERN);
            case "matches" -> arity == 2 && JavaApiTypes.staticOwner(call, PATTERN)
                    || arity == 1 && call.getScope().filter(JavaApiTypes::isString).isPresent();
            case "split" -> (arity == 1 || arity == 2) && call.getScope().filter(JavaApiTypes::isString).isPresent();
            case "replaceAll", "replaceFirst", "splitWithDelimiters" ->
                    arity == 2 && call.getScope().filter(JavaApiTypes::isString).isPresent();
            default -> false;
        };
    }

    public Optional<String> problem(MethodCallExpr call, String regex) {
        Integer flags = PatternFlags.read(call).orElse(null);
        if (flags == null) {
            return Optional.empty();
        }
        if (!PatternFlags.valid(flags)) {
            return TestClasses.isInside(call) ? Optional.empty()
                    : Optional.of("Pattern.compile получит недопустимые флаги (" + flags
                    + ") и выбросит IllegalArgumentException. Проверьте маску флагов.");
        }
        // Каноническая эквивалентность требует расширения перестановок символов при компиляции.
        if ((flags & (Pattern.LITERAL | Pattern.CANON_EQ)) != 0
                || regex.length() > MAX_PATTERN_LENGTH || regex.isEmpty()) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (CONSEQUENCES.containsKey(regex) && !method.equals("matches") && !method.equals("compile")
                && call.getArgument(0).isStringLiteralExpr()) {
            return Optional.of("Метод " + method + " понимает аргумент как регулярное выражение, а "
                    + CONSEQUENCES.get(regex) + ". Если нужен сам символ, используйте Pattern.quote(...).");
        }
        try {
            // Выполняется только синтаксический разбор. Поиск по входной строке не запускается.
            Pattern.compile(regex, flags);
        } catch (PatternSyntaxException error) {
            if (!TestClasses.isInside(call)) {
                String position = error.getIndex() < 0 ? "" : " около позиции " + error.getIndex();
                return Optional.of("Вызов " + method + " выбросит PatternSyntaxException. Ошибка в регулярном"
                        + " выражении" + position + " (" + error.getDescription() + "). Проверьте экранирование"
                        + " спецсимволов или используйте Pattern.quote(...) для обычного текста.");
            }
        } catch (StackOverflowError tooDeep) {
            // Глубина допустимого вложения у JDK анализатора и приложения может отличаться.
        }
        return Optional.empty();
    }
}
