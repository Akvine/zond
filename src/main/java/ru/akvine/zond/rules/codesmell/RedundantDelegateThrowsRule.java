package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ReferenceType;
import ru.akvine.zond.rules.support.InvocationEffects;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class RedundantDelegateThrowsRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.REDUNDANT_DELEGATE_THROWS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет лишние проверяемые исключения при делегировании вызова";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    public static final Set<String> CHECKED = Set.of("java.io.IOException", "java.sql.SQLException",
            "java.text.ParseException", "java.lang.ReflectiveOperationException", "java.lang.InterruptedException",
            "java.lang.ClassNotFoundException", "java.net.URISyntaxException", "java.util.concurrent.ExecutionException");

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> findings = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getThrownExceptions().isEmpty() || !(method.isPrivate() || method.isStatic())
                    || method.getBody().filter(body -> body.getStatements().size() == 1).isEmpty()
                    || method.getAnnotations().stream().anyMatch(item -> !item.getNameAsString().equals("Deprecated"))) {
                continue;
            }
            Statement statement = method.getBody().orElseThrow().getStatement(0);
            Expression expression = statement.isExpressionStmt() ? statement.asExpressionStmt().getExpression()
                    : statement.toReturnStmt().flatMap(value -> value.getExpression()).orElse(null);
            if (expression == null || !(Nodes.unwrap(expression) instanceof MethodCallExpr call)) {
                continue;
            }
            for (ReferenceType exception : method.getThrownExceptions()) {
                if (CHECKED.stream().anyMatch(name -> LibraryTypes.isType(exception, name))
                        && InvocationEffects.excludes(call, exception)) {
                    findings.add(violation(sourceFile, exception, "Вызов '" + call.getNameAsString()
                            + "' и вычисление его аргументов не объявляют " + exception.asString()
                            + ". Проверьте совместимость вызывающего кода перед удалением исключения из throws"));
                }
            }
        }
        return findings;
    }
}
