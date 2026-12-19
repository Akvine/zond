package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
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
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

@Component
public class ArrayCopyForElementRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.ARRAY_COPY_FOR_ELEMENT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет копирование целого источника ради чтения элемента массива в цикле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            if (!(Nodes.unwrap(access.getName()) instanceof MethodCallExpr call)
                    || call.getScope().isEmpty() || isWrite(access) || TestClasses.isInside(call)) {
                continue;
            }
            Expression source = Nodes.unwrap(call.getScope().get());
            String advice = replacement(call, source);
            if (advice != null && LinearSources.repeatedSource(access, source).isPresent()) {
                violations.add(violation(sourceFile, call.getName(),
                        "'" + Nodes.text(access) + "' ради одного элемента повторно создаёт массив из '"
                                + Nodes.text(source) + "'. При N обращениях к источнику длины M это O(N×M). " + advice));
            }
        }
        return violations;
    }

    private boolean isWrite(Expression access) {
        while (access.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            access = parent;
        }
        if (access.getParentNode().orElse(null) instanceof AssignExpr assignment) {
            return assignment.getTarget() == access;
        }
        if (access.getParentNode().orElse(null) instanceof UnaryExpr unary) {
            return switch (unary.getOperator()) {
                case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                default -> false;
            };
        }
        return false;
    }

    private String replacement(MethodCallExpr call, Expression source) {
        int arguments = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "toArray" -> createsArray(call) && LinearSources.isCollection(source)
                    ? "Используйте итератор, прямой доступ для RandomAccess или один снимок неизменных данных" : null;
            case "toCharArray" -> arguments == 0 && isString(source)
                    ? "Для чтения символа по индексу используйте charAt" : null;
            case "getBytes" -> fixedEncoding(call) && isString(source)
                    ? "Вынесите кодирование неизменной строки за цикл, сохранив ту же кодировку" : null;
            default -> null;
        };
    }

    private boolean createsArray(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return call.getArguments().isEmpty();
        }
        Expression buffer = Nodes.unwrap(call.getArgument(0));
        return buffer.isArrayCreationExpr() || buffer.isMethodReferenceExpr()
                && buffer.asMethodReferenceExpr().getIdentifier().equals("new");
    }

    private boolean fixedEncoding(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return true;
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression encoding = Nodes.unwrap(call.getArgument(0));
        return encoding.isStringLiteralExpr() || encoding.isFieldAccessExpr()
                && encoding.asFieldAccessExpr().getScope().toString().equals("StandardCharsets");
    }

    private boolean isString(Expression source) {
        return LibraryTypes.isType(source, "java.lang.String");
    }
}
