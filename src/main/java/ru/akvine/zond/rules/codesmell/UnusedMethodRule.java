package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractUnusedDeclarationRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

@Component
public class UnusedMethodRule extends AbstractUnusedDeclarationRule {

    @Override
    public String code() {
        return RuleCodes.UNUSED_METHOD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет методы, которые нигде не вызываются либо вызываются только"
                + " из такого же неиспользуемого кода";
    }

    @Override
    protected void check(
            SourceFile sourceFile, TypeDeclaration<?> type, ProjectUsages usages, List<Violation> violations) {
        // О неиспользуемом классе сообщает отдельное правило - перечислять еще и его методы незачем
        if (usages.isTypeDead(type) || isInsideDead(type, usages)) {
            return;
        }
        IncompleteMethod fragment = IncompleteMethod.of(sourceFile.unit());
        for (MethodDeclaration method : type.getMethods()) {
            if (fragment.contains(method) || fragment.mentions(method.getNameAsString())) {
                continue;
            }
            Set<String> tests = usages.testCallersOf(method);
            if (!tests.isEmpty()) {
                String users = String.join(", ", tests.stream().limit(3).toList());
                violations.add(violation(sourceFile, method,
                        "Метод '" + type.getNameAsString() + "." + method.getSignature().asString()
                                + "' вызывается только в тестах (" + users + "). Проверьте, подключён ли он"
                                + " к приложению или нужен внешним потребителям API.")
                        .withConfidence(Confidence.SUSPICION));
                continue;
            }
            if (!usages.isMethodDead(method)) {
                continue;
            }

            // Приватный метод без единого вызова находит отдельное правило в пределах файла
            Set<String> callers = usages.callersOf(method);
            if (method.isPrivate() && callers.isEmpty()) {
                continue;
            }

            boolean moduleApi = usages.isModuleApi(method);
            boolean fromApi = usages.isReachableFromModuleApi(method);
            String reason = callers.isEmpty()
                    ? "нигде " + scope(sourceFile) + " не вызывается"
                    // Имена идут по алфавиту: порядок в множестве от запуска к запуску разный, а текст находки
                    // должен оставаться тем же
                    : "вызывается только из неиспользуемого кода (" + String.join(", ", new TreeSet<>(callers)) + ")";
            if (moduleApi) {
                reason = "не имеет достижимых вызовов в проверенных исходниках и может быть частью публичного API модуля";
            } else if (fromApi) {
                reason = "достижим из возможного публичного API модуля, для которого в проверенных исходниках"
                        + " нет вызовов. Прямые вызовы идут из " + String.join(", ", new TreeSet<>(callers));
            }
            String signature = type.getMethodsByName(method.getNameAsString()).size() > 1
                    ? " (" + method.getSignature().asString() + ")" : "";
            violations.add(violation(sourceFile, method,
                    "Метод '" + type.getNameAsString() + "." + method.getNameAsString() + "'" + signature + " " + reason + coverage(sourceFile)
                            + ". Перед удалением проверьте вызовы из других модулей, шаблонов и через рефлексию.")
                    // Открытый метод модуля без точки входа - API, его могут вызывать снаружи проекта
                    .withConfidence(moduleApi || fromApi ? Confidence.SUSPICION : null));
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }
}
