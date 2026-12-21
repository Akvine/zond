package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class FileUploadWithoutValidationRule extends AbstractRule {
    private static final Set<String> UPLOAD_TYPES = Set.of("MultipartFile", "FilePart", "Part");

    // Обращения, по которым проверяют, что именно загрузили
    private static final Set<String> TYPE_CHECKS = Set.of("getContentType", "getOriginalFilename", "getSubmittedFileName",
            "filename", "headers", "probeContentType", "detect", "guessContentTypeFromStream", "getExtension",
            "getFilenameExtension");

    @Override
    public String code() {
        return RuleCodes.FILE_UPLOAD_WITHOUT_VALIDATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сохранение загруженного файла без проверки его типа";
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getBody().isEmpty()) {
                continue;
            }
            for (Parameter parameter : method.getParameters()) {
                if (!UPLOAD_TYPES.contains(LocalTypes.typeName(parameter.getType()))) {
                    continue;
                }
                Optional<MethodCallExpr> stored = UploadStorage.firstUse(method.findAll(MethodCallExpr.class), parameter);
                if (stored.isPresent() && !checkedBefore(stored.get(), parameter)) {
                    violations.add(violation(sourceFile, stored.get(),
                            "Данные загруженного файла '" + parameter.getNameAsString()
                                    + "' передаются на запись. В этом методе не видна проверка типа файла перед записью. "
                                    + "Проверьте допустимые форматы по содержимому файла"));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    private boolean checkedBefore(MethodCallExpr storage, Parameter parameter) {
        return Guards.guardedByBranch(storage, (test, truth) ->
                test.findFirst(MethodCallExpr.class, check -> TYPE_CHECKS.contains(check.getNameAsString())
                        && (check.getScope().filter(scope -> isParameter(scope, parameter)).isPresent()
                        || check.getArguments().stream().anyMatch(arg -> isParameter(arg, parameter)))).isPresent());
    }

    private boolean isParameter(Expression expression, Parameter parameter) {
        Expression value = Nodes.unwrap(expression);
        return LocalTypes.findDeclaration(value).orElse(null) == parameter;
    }
}
