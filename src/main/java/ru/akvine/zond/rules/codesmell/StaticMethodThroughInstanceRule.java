package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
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
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Types;

@Component
public class StaticMethodThroughInstanceRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.STATIC_METHOD_THROUGH_INSTANCE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет статические методы, вызванные через переменную объекта";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            Expression receiver = call.getScope().orElse(null);
            if (receiver == null || !receiver.isNameExpr() && !receiver.isFieldAccessExpr()
                    || LocalTypes.findDeclaration(receiver).isEmpty()) {
                continue;
            }
            boolean redirects = "setFollowRedirects".equals(call.getNameAsString())
                    && call.getArguments().size() == 1
                    && LibraryTypes.isType(receiver, "java.net.HttpURLConnection");
            if (redirects) {
                violations.add(violation(sourceFile, call, "setFollowRedirects меняет общую настройку "
                        + "для новых соединений. Для текущего соединения есть setInstanceFollowRedirects. "
                        + "Если нужна общая настройка, вызовите HttpURLConnection.setFollowRedirects"));
            } else if (Types.bytecodeMethod(call).filter(ResolvedMethodDeclaration::isStatic).isPresent()) {
                violations.add(violation(sourceFile, call, "Статический метод " + call.getNameAsString()
                        + " вызван через переменную. Укажите тип явно, чтобы было видно, что выбор метода "
                        + "не зависит от экземпляра"));
            }
        }
        return violations;
    }
}
