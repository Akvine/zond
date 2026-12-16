package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

@Component
public class SingleCharacterSearchRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.SINGLE_CHARACTER_SEARCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет поиск одного символа через строковую перегрузку String.indexOf и String.lastIndexOf";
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
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (isCharacterSearch(call)) {
                violations.add(violation(sourceFile, call, "В " + call.getNameAsString()
                        + " ищется один символ. Символьный литерал явно выражает намерение "
                        + "и выбирает перегрузку для кода символа"));
            }
        }
        return violations;
    }

    public boolean isCharacterSearch(MethodCallExpr call) {
        if (!call.getNameAsString().equals("indexOf") && !call.getNameAsString().equals("lastIndexOf")) {
            return false;
        }
        if (call.getArguments().isEmpty() || call.getArguments().size() > 2 || call.getScope().isEmpty()) {
            return false;
        }
        Expression needle = Nodes.unwrap(call.getArgument(0));
        if (!needle.isStringLiteralExpr()) {
            return false;
        }
        String text = needle.asStringLiteralExpr().asString();
        if (text.length() != 1 || Character.isSurrogate(text.charAt(0))) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().get());
        return receiver.isStringLiteralExpr() || LibraryTypes.isType(receiver, "java.lang.String");
    }
}
