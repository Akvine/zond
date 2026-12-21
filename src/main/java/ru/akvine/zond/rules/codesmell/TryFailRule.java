package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.TestAssertions;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class TryFailRule extends AbstractRule implements ContextRule {
    private static final String FAIL = "fail";
    private static final Set<String> CATCH_FAILURE = Set.of("AssertionError", "Error", "Throwable");
    private static final Pattern OLD_JUNIT = Pattern.compile("(?:3\\.[0-9]+|4\\.(?:[0-9]|1[0-2]))(?:\\.[0-9]+)*");

    @Override
    public String code() {
        return RuleCodes.TRY_FAIL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет проверку исключения через try / fail() / catch вместо assertThrows";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<String> versions = context.textFiles().stream()
                .flatMap(file -> BuildFiles.dependencies(file, context.folderFiles()).stream())
                .filter(dependency -> dependency.coordinates().equals("junit:junit") && !dependency.managed())
                .map(BuildFiles.Dependency::version).distinct().toList();
        boolean legacy = versions.size() == 1 && OLD_JUNIT.matcher(versions.getFirst()).matches();
        return context.sources().stream().flatMap(file -> checkFile(file, legacy).stream()).toList();
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkFile(sourceFile, false);
    }

    private List<Violation> checkFile(SourceFile sourceFile, boolean legacy) {
        return sourceFile.nodesOf(TryStmt.class).stream()
                .filter(tryStmt -> !tryStmt.getCatchClauses().isEmpty() && endsWithFail(tryStmt))
                .map(tryStmt -> report(sourceFile, tryStmt, legacy))
                .toList();
    }

    private Violation report(SourceFile file, TryStmt attempt, boolean legacy) {
        boolean catchesFailure = attempt.getCatchClauses().stream()
                .map(handler -> handler.getParameter().getType())
                .anyMatch(type -> type.isUnionType() ? type.asUnionType().getElements().stream()
                        .map(LocalTypes::typeName).anyMatch(CATCH_FAILURE::contains)
                        : CATCH_FAILURE.contains(LocalTypes.typeName(type)));
        if (catchesFailure) {
            return violation(file, attempt, "Обработчик может перехватить AssertionError из fail()."
                    + " Уточните тип ожидаемой ошибки, чтобы тест не прошёл при отсутствии исключения.")
                    .withLevel(ErrorLevel.MAJOR);
        }
        if (legacy && file.unit().getImports().stream()
                .anyMatch(item -> item.getNameAsString().startsWith("org.junit.Assert"))) {
            return violation(file, attempt, "В используемой версии JUnit нет assertThrows. Сохраните fail()"
                    + " в конце try. При обновлении до JUnit 4.13 или новее можно перейти на assertThrows,"
                    + " сохранив проверки из catch и очистку из finally.")
                    .withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION);
        }
        return violation(file, attempt, "Проверка исключения через try и fail(). При поддержке assertThrows"
                + " можно явно указать ожидаемый тип и сохранить проверки из catch и очистку из finally.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // Последний оператор блока try - вызов fail(...)
    private boolean endsWithFail(TryStmt tryStmt) {
        List<Statement> statements = tryStmt.getTryBlock().getStatements();
        if (statements.isEmpty() || !statements.get(statements.size() - 1).isExpressionStmt()) {
            return false;
        }
        return statements.get(statements.size() - 1).asExpressionStmt().getExpression().toMethodCallExpr()
                .filter(call -> FAIL.equals(call.getNameAsString()) && TestAssertions.libraryCall(call))
                .isPresent();
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }
}
