package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ConstraintWithoutValidatedRule extends AbstractRule {
    // Контроллеры сюда не входят: тело запроса с @Valid проверяет сам Spring MVC
    private static final Set<String> BEAN_ANNOTATIONS = Set.of("Service", "Component", "Repository");
    private static final Set<String> MANUAL_CHECKS = Set.of(
            "notNull", "requireNonNull", "checkNotNull", "isNotNull", "notEmpty", "hasText", "notBlank");

    @Override
    public String code() {
        return RuleCodes.CONSTRAINT_WITHOUT_VALIDATED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ограничения на параметрах методов бина без @Validated на классе";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (!Annotations.hasAny(type, BEAN_ANNOTATIONS) || Constraints.validated(type)) {
                continue;
            }
            // Об одном классе сообщаем один раз - на первом методе с ограничениями
            for (MethodDeclaration method : type.getMethods()) {
                Optional<Parameter> constrained = method.getParameters().stream()
                        .filter(parameter -> Constraints.hasAny(parameter) || Constraints.cascaded(parameter))
                        // @NotNull String id и тут же Assert.notNull(id, ...): аннотация - пометка, проверка уже есть
                        .filter(parameter -> !isCheckedManually(method, parameter))
                        .findFirst();
                if (constrained.isPresent() && !method.isPrivate()) {
                    violations.add(violation(sourceFile, constrained.get(),
                            "У параметра '" + constrained.get().getNameAsString() + "' метода '"
                                    + method.getNameAsString() + "' есть аннотации валидации. Для компонента '"
                                    + type.getNameAsString() + "' не найдено @Validated. Проверьте, где включена"
                                    + " валидация методов и вызывается ли метод через прокси."));
                    break;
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
        return ErrorType.LOGICAL;
    }

    private boolean isCheckedManually(MethodDeclaration method, Parameter parameter) {
        if (Constraints.cascaded(parameter) || method.getBody().isEmpty()
                || parameter.getAnnotations().stream().filter(Constraints::isConstraint)
                .anyMatch(annotation -> !annotation.getName().getIdentifier().equals("NotNull"))) {
            return false;
        }
        // Прямые проверки до использования параметра. Условные проверки и вызовы внутри лямбд не подходят.
        for (Statement statement : method.getBody().get().getStatements()) {
            if (!statement.isExpressionStmt()
                    || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                    || !MANUAL_CHECKS.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
                return false;
            }
            if (LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == parameter) {
                return true;
            }
        }
        return false;
    }
}
