package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.util.ArrayList;
import java.util.List;

@Component
public class LargeAnonymousClassRule extends SyntaxRule {
    private static final RuleParameter MAX_LINES =
            new RuleParameter("max-lines", 20, "Допустимое число строк анонимной реализации");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_LINES);
    }

    @Override
    public String code() {
        return RuleCodes.LARGE_ANONYMOUS_CLASS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет длинные тела анонимных классов, которые можно вынести в отдельную реализацию";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        int threshold = value(MAX_LINES);
        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (creation.getAnonymousClassBody().filter(body -> !body.isEmpty()).isEmpty()) {
                continue;
            }
            int lines = bodyLength(creation);
            if (lines > threshold) {
                violations.add(violation(sourceFile, creation, "Анонимный класс '" + creation.getType()
                        + "' занимает " + lines + " строк. Рассмотрите именованную реализацию, "
                        + "сохранив доступ к захваченным переменным"));
            }
        }
        return violations;
    }

    public int bodyLength(ObjectCreationExpr creation) {
        // Загрузчик освобождает токены, но сохраняет диапазоны узлов. Переносы до первого
        // члена не доказывают, что тело уже началось. Учитываем смежную строку открытия.
        int first = creation.getAnonymousClassBody().flatMap(body -> body.getFirst())
                .flatMap(member -> member.getBegin()).map(position -> position.line).orElse(0);
        if (first == 0) {
            return 0;
        }
        int lastArgument = creation.getArguments().getLast().flatMap(argument -> argument.getEnd())
                .or(creation.getType()::getEnd).map(position -> position.line).orElse(0);
        int start = lastArgument == first - 1 ? lastArgument : first;
        return creation.getEnd().map(end -> end.line - start + 1).orElse(0);
    }
}
