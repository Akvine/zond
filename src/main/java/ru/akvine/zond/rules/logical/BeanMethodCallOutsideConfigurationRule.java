package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class BeanMethodCallOutsideConfigurationRule extends AbstractRule {
    private static final String BEAN = "Bean";
    private static final Set<String> CONFIGURATIONS = Set.of("Configuration", "TestConfiguration",
            "SpringBootConfiguration", "SpringBootApplication");

    @Override
    public String code() {
        return RuleCodes.BEAN_METHOD_CALL_OUTSIDE_CONFIGURATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы @Bean-методов друг из друга в классах без @Configuration";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            List<MethodDeclaration> beanMethods = type.getMethods().stream()
                    .filter(method -> Annotations.has(method, BEAN))
                    .toList();
            if (beanMethods.isEmpty()) {
                continue;
            }
            boolean intercepted = isProxiedConfiguration(type);
            for (MethodDeclaration method : beanMethods) {
                for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                    if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                            || call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null) != type) {
                        continue;
                    }
                    MethodDeclaration target = MethodCalls.findCallee(call, type).orElse(null);
                    if (target != null && Annotations.has(target, BEAN)
                            && (!intercepted || target.isStatic() || target.isPrivate() || target.isFinal())) {
                        violations.add(violation(sourceFile, call, "Прямой вызов @Bean-метода '"
                                + call.getNameAsString() + "' не перехватывается Spring и может создать второй экземпляр."
                                + " Получайте бин через параметр фабричного метода."));
                    }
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

    private boolean isProxiedConfiguration(ClassOrInterfaceDeclaration type) {
        return Annotations.findEffective(type, CONFIGURATIONS)
                .filter(annotation -> AnnotationValues.expressions(annotation, Set.of("proxyBeanMethods"))
                        .stream().noneMatch(value -> ConstantValues.condition(value).filter(Boolean.FALSE::equals).isPresent()))
                .isPresent();
    }
}
