package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.retry.RetryPolicy;
import ru.akvine.zond.rules.support.retry.RetryValues;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class RetryableWithoutRecoverRule extends AbstractRule {
    private static final String RECOVER = "Recover";

    // Операции, повтор которых создает дубль: второе письмо, второе списание, вторая запись
    private static final Pattern NOT_IDEMPOTENT = Pattern.compile("^(send|create|charge|pay|transfer|insert|post|add)([A-Z].*)?$");

    @Override
    public String code() {
        return RuleCodes.RETRYABLE_WITHOUT_RECOVER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет @Retryable без @Recover и повтор операций, которые нельзя выполнять дважды";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            List<MethodDeclaration> recovery = type.getMethods().stream()
                    .filter(method -> Annotations.has(method, RECOVER)).toList();
            for (MethodDeclaration method : type.getMethods()) {
                RetryPolicy policy = RetryPolicy.of(method);
                if (policy.family() != RetryPolicy.Family.SPRING_RETRY || !policy.repeats()
                        || Annotations.has(method, "Idempotent") || Annotations.has(type, "Idempotent")) {
                    continue;
                }
                String name = method.getNameAsString();
                if (NOT_IDEMPOTENT.matcher(name).matches()) {
                    violations.add(violation(sourceFile, method,
                            "@Retryable на методе '" + name + "' может повторить уже выполненную операцию после потери"
                                    + " ответа. Проверьте идемпотентность записи или отправки."));
                } else if (!canRecover(method, policy, recovery)) {
                    violations.add(violation(sourceFile, method,
                            "Для @Retryable на методе '" + name + "' не найден локальный @Recover."
                                    + " Если исключение после последней попытки должен обработать вызывающий код,"
                                    + " проверьте его контракт. При необходимости задайте локальный сценарий восстановления."));
                }
            }
        }
        return violations;
    }

    private boolean canRecover(MethodDeclaration method, RetryPolicy policy, List<MethodDeclaration> recovery) {
        String named = RetryValues.member(policy.annotation(), "recover");
        for (MethodDeclaration candidate : recovery) {
            if (named != null && !named.isBlank() && !named.equals(candidate.getNameAsString())) {
                continue;
            }
            if (method.getType().isVoidType() != candidate.getType().isVoidType()) {
                continue;
            }
            if (candidate.getParameters().size() <= method.getParameters().size() + 1) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
