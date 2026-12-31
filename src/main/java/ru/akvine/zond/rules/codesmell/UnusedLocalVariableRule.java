package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Resources;

@Component
public class UnusedLocalVariableRule extends AbstractRule {
    private static final Set<String> IGNORED_NAMES = Set.of("_", "ignored", "ignore", "unused");
    private static final Pattern IGNORED_SUFFIX = Pattern.compile("\\w+(Ignored|Unused)");
    private static final Set<String> SUPPRESSIONS = Set.of(
            "unused", "all", "UnusedAssignment", "UnusedLocalVariable", RuleCodes.UNUSED_LOCAL_VARIABLE_RULE_CODE);

    @Override
    public String code() {
        return RuleCodes.UNUSED_LOCAL_VARIABLE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет локальные переменные без чтений и присваивания, результат которых не доходит до чтения";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        IncompleteMethod fragment = IncompleteMethod.of(sourceFile.unit());
        for (LocalValueUsage.Finding finding : LocalValueUsage.analyze(sourceFile,
                variable -> !fragment.contains(variable) && candidate(variable))) {
            SimpleName identifier = finding.identifier();
            String name = identifier.getIdentifier();
            String message = finding.unusedVariable()
                    ? "Локальная переменная '" + name + "' объявлена, но её значение нигде не используется."
                    : "Значение, записанное в '" + name + "', не читается до следующей записи или выхода из области видимости.";
            if (finding.preserveEvaluation()) {
                message += " При удалении записи сохраните нужные вызовы, побочные эффекты и проверки исключений.";
            }
            FindingEvidence.Kind kind = finding.unusedVariable() ? FindingEvidence.Kind.SYNTAX : FindingEvidence.Kind.FLOW;
            violations.add(violation(sourceFile, identifier, message)
                    .withEvidence(FindingEvidence.at(identifier, kind, List.of())));
        }
        return violations;
    }

    public boolean candidate(VariableDeclarator variable) {
        String name = variable.getNameAsString();
        if (!Resources.isLocalVariable(variable) || IGNORED_NAMES.contains(name) || IGNORED_SUFFIX.matcher(name).matches()) {
            return false;
        }
        VariableDeclarationExpr declaration = (VariableDeclarationExpr) variable.getParentNode().orElseThrow();
        return declaration.getAnnotations().stream()
                .filter(annotation -> annotation.getName().getIdentifier().equals("SuppressWarnings"))
                .noneMatch(annotation -> annotation.findFirst(StringLiteralExpr.class,
                        literal -> SUPPRESSIONS.contains(literal.asString())).isPresent());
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
