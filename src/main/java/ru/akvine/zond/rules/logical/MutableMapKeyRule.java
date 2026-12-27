package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.KeyMembership;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class MutableMapKeyRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.MUTABLE_MAP_KEY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет объект, который изменяют после того, как положили ключом в Map или в Set";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        return sourceFiles.stream().flatMap(sourceFile -> check(sourceFile, classes).stream()).toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private List<Violation> check(SourceFile sourceFile, ProjectClasses classes) {
        List<Violation> violations = new ArrayList<>();
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            KeyMembership entry = KeyMembership.of(call, classes).orElse(null);
            if (entry == null) {
                continue;
            }
            for (Expression change : entry.changes()) {
                if (reported.add(change)) {
                    String name = call.getArgument(0).toString();
                    int line = call.getBegin().map(position -> position.line).orElse(0);
                    violations.add(violation(sourceFile, change, "Объект '" + name
                            + "' изменяется после добавления в коллекцию (строка " + line
                            + "). Изменение ключа может нарушить поиск записи. Завершите заполнение до вставки"
                            + " или используйте неизменяемый снимок ключа."));
                }
            }
        }
        return violations;
    }
}
