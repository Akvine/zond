package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class DuplicateCodeRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MIN_LINES =
            new RuleParameter("min-lines", 10, "Тела короче этого числа строк копиями не считаются");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MIN_LINES);
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_CODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет методы с одинаковым телом";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        // Сохраняем ссылки на уже разобранные методы. При совпадении хешей сверяем полный текст.
        Map<Integer, List<MethodDeclaration>> known = new HashMap<>();
        int threshold = value(MIN_LINES);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (method.getBody().isEmpty() || TestClasses.isInside(method)) {
                    continue;
                }
                String body = Nodes.text(method.getBody().get());
                if (body.lines().limit(threshold).count() < threshold) {
                    continue;
                }
                List<MethodDeclaration> candidates = known.computeIfAbsent(body.hashCode(), key -> new ArrayList<>(1));
                MethodDeclaration first = firstMatching(candidates, body);
                if (first == null) {
                    candidates.add(method);
                } else {
                    violations.add(violation(sourceFile, method,
                            "Тело метода '" + location(method) + "' дословно повторяет '" + location(first)
                                    + "' после удаления комментариев и форматирования. Проверьте, можно ли выделить общий метод.")
                            .confirmedBySyntax("Тела методов совпадают после нормализации кода."));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    private MethodDeclaration firstMatching(List<MethodDeclaration> candidates, String body) {
        for (MethodDeclaration candidate : candidates) {
            if (Nodes.text(candidate.getBody().orElseThrow()).equals(body)) {
                return candidate;
            }
        }
        return null;
    }

    private String location(MethodDeclaration method) {
        String owner = method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                ? type.getFullyQualifiedName().orElse(type.getNameAsString()) + "." : "";
        String line = method.getBegin().map(position -> ":" + position.line).orElse("");
        return owner + method.getNameAsString() + line;
    }
}
