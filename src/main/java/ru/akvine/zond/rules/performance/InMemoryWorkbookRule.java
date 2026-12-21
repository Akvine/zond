package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

@Component
public class InMemoryWorkbookRule extends AbstractRule {
    // Apache POI: эти книги целиком держат документ в памяти
    private static final Set<String> IN_MEMORY_WORKBOOKS = Set.of("XSSFWorkbook", "HSSFWorkbook");
    private static final Set<String> SERIALIZATION = Set.of("write", "toByteArray", "mapToBytes", "serialize", "close");

    @Override
    public String code() {
        return RuleCodes.IN_MEMORY_WORKBOOK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет создание Excel-документа целиком в памяти (XSSFWorkbook)";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Книга без аргументов создается для записи; с аргументом - это чтение готового файла
        return sourceFile.nodesOf(ObjectCreationExpr.class).stream()
                .filter(creation -> IN_MEMORY_WORKBOOKS.contains(creation.getType().getNameAsString()))
                .filter(creation -> creation.getArguments().isEmpty())
                .filter(creation -> !emptyFixture(sourceFile, creation))
                .map(creation -> violation(sourceFile, creation, "'" + creation + "' хранит книгу в памяти."
                        + " На больших выгрузках оцените потребление памяти."
                        + (creation.getType().getNameAsString().equals("HSSFWorkbook")
                        ? " Если допустим переход с XLS на XLSX, рассмотрите потоковую запись SXSSFWorkbook."
                        : " Для последовательной записи строк рассмотрите SXSSFWorkbook.")))
                .toList();
    }

    private boolean emptyFixture(SourceFile file, ObjectCreationExpr creation) {
        return creation.getParentNode().orElse(null) instanceof VariableDeclarator workbook
                && TestClasses.isFixture(file, creation) && creation.findAncestor(MethodDeclaration.class)
                .filter(TestClasses::isTestMethod)
                .filter(method -> method.findAll(NameExpr.class).stream()
                        .filter(use -> LocalTypes.findDeclaration(use).orElse(null) == workbook)
                        .allMatch(use -> use.getParentNode().orElse(null) instanceof MethodCallExpr call
                                && SERIALIZATION.contains(call.getNameAsString())))
                .filter(method -> method.findFirst(Statement.class, Nodes::isLoop).isEmpty()
                        && method.findFirst(LambdaExpr.class).isEmpty()).isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
