package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ResponseMedia;
import ru.akvine.zond.rules.support.Taint;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ResponseWriteWithoutEscapingRule extends AbstractTaintRule {
    private static final Set<String> WRITE_METHODS = Set.of("write", "print", "println", "append", "printf", "format");
    private static final String GET_WRITER = "getWriter()";
    private static final String GET_OUTPUT_STREAM = "getOutputStream()";

    @Override
    public String code() {
        return RuleCodes.RESPONSE_WRITE_WITHOUT_ESCAPING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вывод данных запроса в HTTP-ответ без экранирования (XSS)";
    }

    @Override
    protected List<Violation> check(SourceFile sourceFile, Taint taint) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!WRITE_METHODS.contains(call.getNameAsString())
                    || call.getScope().filter(this::isResponseOutput).isEmpty()) {
                continue;
            }
            Optional<Taint.Source> input = call.getArguments().stream()
                    .map(taint::findSource).flatMap(Optional::stream).findFirst();
            if (input.isEmpty()) {
                continue;
            }
            if (ResponseMedia.writesJson(call)) {
                if (TestClasses.isFixture(sourceFile, call)) {
                    taint.takeConfidence();
                    continue;
                }
                violations.add(violation(taint, sourceFile, call,
                        "В JSON-ответ вручную записываются данные '" + input.get()
                                + "'. Проверьте экранирование строк при сериализации JSON.")
                        .withConfidence(Confidence.SUSPICION));
                continue;
            }
            violations.add(violation(taint, sourceFile, call,
                    "В ответ выводятся данные '" + input.get() + "'. Если ответ обрабатывается как HTML,"
                            + " проверьте экранирование для соответствующего контекста страницы."));
        }
        return violations;
    }

    // Данные попадают в ответ браузеру: экранирование для другого места их не обезвреживает
    @Override
    protected Taint.Sink sink() {
        return Taint.Sink.HTML;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    // response.getWriter().write(...) либо переменная, в которую этот writer сохранен
    private boolean isResponseOutput(Expression scope) {
        String direct = scope.toString();
        if (direct.contains(GET_WRITER) || direct.contains(GET_OUTPUT_STREAM)) {
            return true;
        }
        return LocalTypes.findInitializer(scope)
                .map(Expression::toString)
                .filter(text -> text.contains(GET_WRITER) || text.contains(GET_OUTPUT_STREAM))
                .isPresent();
    }
}
