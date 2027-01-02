package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.BodyDeclaration;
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
import ru.akvine.zond.rules.flow.BytecodeContracts;

@Component
public class DeprecatedLibraryCallRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.DEPRECATED_LIBRARY_CALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет вызовы устаревших перегрузок в подключённых библиотеках";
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
        if (!sourceFile.unit().containsData(BytecodeContracts.KEY)) {
            return List.of();
        }
        BytecodeContracts contracts = sourceFile.unit().getData(BytecodeContracts.KEY);
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (contracts.annotations(call).deprecated() && !insideDeprecatedApi(call)) {
                violations.add(violation(sourceFile, call.getName(), "Используемая перегрузка " + call.getNameAsString()
                        + " помечена @Deprecated в подключённой версии библиотеки"
                        + contracts.version(call).map(value -> " " + value).orElse("") + ". "
                        + "Проверьте рекомендованную замену в документации этой версии"));
            }
        }
        return violations;
    }

    public boolean insideDeprecatedApi(MethodCallExpr call) {
        return call.findAncestor(BodyDeclaration.class, member -> member.isAnnotationPresent("Deprecated")
                || member.isAnnotationPresent("java.lang.Deprecated")).isPresent();
    }
}
