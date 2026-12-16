package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class TextContentEqualityRule extends AbstractRule {
    private static final String STRING = "java.lang.String";
    private static final String CHAR_SEQUENCE = "java.lang.CharSequence";
    private static final String ASCII_STRING = "io.netty.util.AsciiString";

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("equals") || call.getArguments().size() != 1
                    || call.getScope().isEmpty()) {
                continue;
            }
            Expression receiver = Nodes.unwrap(call.getScope().get());
            Expression argument = Nodes.unwrap(call.getArgument(0));
            if (receiver.equals(argument)) {
                continue;
            }
            String type = receiverType(receiver);
            if (type.isEmpty() || !textArgument(argument, type) || sameImplementation(call, argument, type)) {
                continue;
            }
            violations.add(violation(sourceFile, call, "Метод " + type.substring(type.lastIndexOf('.') + 1)
                    + ".equals проверяет тип аргумента. Другая реализация CharSequence с тем же текстом"
                    + " не пройдёт проверку. Для сравнения символов используйте contentEquals после проверки на null"));
        }
        return violations;
    }

    public String receiverType(Expression receiver) {
        if (LibraryTypes.isType(receiver, STRING)) {
            return STRING;
        }
        return LibraryTypes.isType(receiver, ASCII_STRING) ? ASCII_STRING : "";
    }

    public boolean textArgument(Expression value, String receiverType) {
        return LibraryTypes.isType(value, CHAR_SEQUENCE)
                || receiverType.equals(ASCII_STRING) && LibraryTypes.isType(value, STRING);
    }

    public boolean sameImplementation(MethodCallExpr call, Expression argument, String type) {
        if (LocalTypes.stableLocal(argument).flatMap(VariableDeclarator::getInitializer)
                .filter(initializer -> LibraryTypes.isType(initializer, type)).isPresent()) {
            return true;
        }
        if (!argument.isNameExpr() && !argument.isFieldAccessExpr()) {
            return false;
        }
        return Guards.isProven(call, (check, truth) -> truth && check instanceof InstanceOfExpr test
                && Nodes.unwrap(test.getExpression()).equals(argument)
                && LibraryTypes.isType(test.getType(), type), assertion -> false);
    }

    @Override
    public String code() {
        return RuleCodes.TEXT_CONTENT_EQUALITY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет сравнения текста через equals, которые зависят от реализации CharSequence";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
