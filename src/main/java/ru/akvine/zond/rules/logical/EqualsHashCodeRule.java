package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class EqualsHashCodeRule extends AbstractRule {
    // Lombok и AutoValue сгенерируют оба метода сами
    private static final Set<String> GENERATING_ANNOTATIONS =
            Set.of("EqualsAndHashCode", "Data", "Value", "AutoValue", "AutoOneOf");

    @Override
    public String code() {
        return RuleCodes.EQUALS_HASH_CODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет классы, где переопределен только один из методов equals и hashCode";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (type.isInterface()
                    || TestClasses.annotationNames(type).stream().anyMatch(GENERATING_ANNOTATIONS::contains)) {
                continue;
            }

            Optional<MethodDeclaration> equals = findMethod(type, "equals", 1);
            Optional<MethodDeclaration> hashCode = findMethod(type, "hashCode", 0);

            if (equals.isEmpty() && type.isAbstract() && type.getExtendedTypes().isEmpty()
                    && type.getMethodsByName("hashCode").stream().noneMatch(method -> method.getParameters().isEmpty())) {
                type.getMethodsByName("equals").stream().filter(MethodDeclaration::isAbstract)
                        .filter(MethodCalls::overridesObjectEquals).findFirst().ifPresent(method ->
                                violations.add(violation(sourceFile, method, "Абстрактный equals(Object) требует от"
                                        + " наследников нового сравнения. Проверьте, не нужен ли также абстрактный hashCode()")
                                        .withLevel(ErrorLevel.MINOR)));
            }
            if (equals.isPresent() && hashCode.isEmpty() && !delegatesToSuper(equals.get())) {
                violations.add(violation(sourceFile, equals.get(),
                        "В классе '" + type.getNameAsString() + "' переопределен equals без hashCode:"
                                + " равные объекты попадут в разные корзины HashMap / HashSet"));
            }
            // hashCode без equals договор HashMap не нарушает: равные по ссылке объекты и так дают один хэш.
            // У наследника (FunctionType extends ... JSType) equals обычно объявлен у предка
            if (hashCode.isPresent() && equals.isEmpty() && type.getExtendedTypes().isEmpty()) {
                violations.add(violation(sourceFile, hashCode.get(),
                        "В классе '" + type.getNameAsString() + "' переопределен hashCode без equals:"
                                + " проверьте, намеренно ли сохранено сравнение по ссылке")
                        .withLevel(ErrorLevel.MINOR));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public boolean delegatesToSuper(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("equals")
                || call.getScope().filter(Expression::isSuperExpr).isEmpty() || call.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        return argument.isNameExpr() && argument.asNameExpr().getNameAsString()
                .equals(method.getParameter(0).getNameAsString());
    }

    private Optional<MethodDeclaration> findMethod(ClassOrInterfaceDeclaration type, String name, int parameters) {
        return type.getMethodsByName(name).stream()
                .filter(method -> method.getParameters().size() == parameters)
                .filter(method -> !method.isStatic())
                .filter(method -> parameters == 1 ? MethodCalls.overridesObjectEquals(method)
                        : method.getType().asString().equals("int"))
                // @Memoized public abstract int hashCode(): объявление без тела ничего не переопределяет
                .filter(method -> method.getBody().isPresent())
                .findFirst();
    }
}
