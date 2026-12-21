package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class SecretComparisonRule extends AbstractRule implements ProjectRule {
    private static final String EQUALS = "equals";

    @Override
    public String code() {
        return RuleCodes.SECRET_COMPARISON_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сравнение паролей, токенов и подписей через equals";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProtectedProperties properties = ProtectedProperties.of(sourceFiles);
        return sourceFiles.stream().flatMap(sourceFile -> check(sourceFile, properties).stream()).toList();
    }

    private List<Violation> check(SourceFile sourceFile, ProtectedProperties properties) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> EQUALS.equals(call.getNameAsString()) && call.getArguments().size() == 1)
                .filter(call -> call.getScope().isPresent()
                        && comparesSecrets(call.getScope().get(), call.getArgument(0), properties))
                .filter(call -> !TestClasses.isInside(call))
                .map(call -> violation(sourceFile, call,
                        "Проверьте назначение сравнения через equals. Если оно проверяет секрет,"
                                + " используйте API безопасной проверки. Для паролей предпочтителен PasswordEncoder.matches(...)."))
                .toList();
    }

    // О том, что сравнивается секрет, говорит только имя переменной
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
        return ErrorType.SECURITY;
    }

    // Сравнение с литералом ("".equals(token)) - проверка на пустоту, а не сверка секрета
    private boolean comparesSecrets(Expression left, Expression right, ProtectedProperties properties) {
        if (Nodes.unwrap(left).isLiteralExpr() || Nodes.unwrap(right).isLiteralExpr()) {
            return false;
        }
        return !comparesSubmittedPasswords(Nodes.unwrap(left), Nodes.unwrap(right))
                && (isSecret(left, properties) || isSecret(right, properties));
    }

    // Оба введённых значения принадлежат одной форме. Сохранённое значение здесь не участвует.
    private boolean comparesSubmittedPasswords(Expression left, Expression right) {
        if (!(left instanceof MethodCallExpr first) || !(right instanceof MethodCallExpr second)
                || !first.getArguments().isEmpty() || !second.getArguments().isEmpty()
                || first.getScope().isEmpty() || second.getScope().isEmpty()) {
            return false;
        }
        String a = first.getNameAsString();
        String b = second.getNameAsString();
        if (!isPasswordPair(a, b) && !isPasswordPair(b, a)) {
            return false;
        }
        Expression owner = Nodes.unwrap(first.getScope().get());
        if (!owner.isNameExpr() || !owner.equals(Nodes.unwrap(second.getScope().get()))
                || !(LocalTypes.findDeclaration(owner).orElse(null) instanceof Parameter parameter)) {
            return false;
        }
        String type = LocalTypes.typeName(parameter.getType());
        return type.endsWith("Request") || type.endsWith("Form");
    }

    private boolean isPasswordPair(String first, String second) {
        return first.equals("getNewPassword") && Set.of("getOldPassword", "getCurrentPassword",
                "getConfirmPassword", "getPasswordConfirmation", "getRepeatPassword").contains(second)
                || first.equals("getPassword") && Set.of("getConfirmPassword", "getPasswordConfirmation",
                "getRepeatPassword").contains(second);
    }

    // Хеш и шифртекст подбирать по времени ответа бессмысленно; константа с названием вида значения
    // (SECRET = "Secret") секретом не является
    private boolean isSecret(Expression expression, ProtectedProperties properties) {
        if (!Secrets.isSecretName(nameOf(expression)) || properties.isProtectedValue(expression)) {
            return false;
        }
        Optional<String> constant = Nodes.unwrap(expression).isNameExpr()
                ? LocalTypes.findField(expression, nameOf(expression))
                        .flatMap(VariableDeclarator::getInitializer)
                        .flatMap(StringLiterals::textOf)
                : Optional.empty();
        return constant.isEmpty() || Secrets.isSecretValue(constant.get());
    }

    // user.getPassword() -> password: о секрете говорит свойство, а не слово get
    private String nameOf(Expression expression) {
        String name = MethodCalls.receiverName(expression);
        return name.startsWith("get") && name.length() > 3 ? name.substring(3) : name;
    }
}
