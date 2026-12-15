package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class EqualsWrongSignatureRule extends AbstractRule {
    private static final String EQUALS = "equals";
    private static final String HASH_CODE = "hashCode";
    private static final String TO_STRING = "toString";
    private static final String COMPARE_TO = "compareTo";
    private static final String BOOLEAN = "boolean";
    private static final String INT = "int";
    private static final String STRING = "String";

    // Опечатка в имени: метод не переопределяет метод Object, а объявляет новый
    private static final Map<String, String> MISSPELLED = Map.of(
            "hashcode", "hashCode",
            "tostring", "toString",
            "equal", "equals",
            "compareto", "compareTo");

    @Override
    public String code() {
        return RuleCodes.EQUALS_WRONG_SIGNATURE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет equals, hashCode и toString с неверной сигнатурой или опечаткой в имени";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            boolean overridesEquals = type.getMethodsByName(EQUALS).stream().anyMatch(MethodCalls::overridesObjectEquals);

            for (MethodDeclaration method : type.getMethods()) {
                String name = method.getNameAsString();

                // equals(Order other) рядом с настоящим equals(Object) - допустимая перегрузка
                if (EQUALS.equals(name) && overridesEquals && method.isPrivate() && resemblesEquals(method)
                        && type.getMethodsByName(EQUALS).stream().filter(MethodCalls::overridesObjectEquals)
                        .noneMatch(this::callsEqualityHelper)) {
                    violations.add(violation(sourceFile, method, "Закрытая перегрузка equals может изменить выбор"
                            + " метода внутри класса. Дайте вспомогательной проверке отдельное имя")
                            .withLevel(ErrorLevel.MINOR));
                }
                if (EQUALS.equals(name) && !overridesEquals && resemblesEquals(method)) {
                    violations.add(violation(sourceFile, method,
                            "equals(" + method.getParameter(0).getType() + ") не переопределяет equals(Object)."
                                    + " Для сравнения в коллекциях нужен нестатический метод"
                                    + " public boolean equals(Object other) с аннотацией @Override"));
                }

                String expected = MISSPELLED.get(name);
                if (expected != null && !name.equals(expected) && hasSignatureOf(method, expected)) {
                    violations.add(violation(sourceFile, method,
                            "Метод '" + name + "' вместо '" + expected + "': из-за опечатки это новый метод,"
                                    + " а не переопределение, вызываться он не будет; исправьте имя и добавьте"
                                    + " @Override"));
                }
            }
        }
        for (EnumDeclaration type : sourceFile.nodesOf(EnumDeclaration.class)) {
            for (MethodDeclaration method : type.getMethodsByName(EQUALS)) {
                if (resemblesEquals(method)) {
                    violations.add(violation(sourceFile, method, "Метод equals в перечислении '"
                            + type.getNameAsString() + "' перегружает final-метод Enum.equals(Object)."
                            + " Для сравнения констант используйте ==, для другой проверки выберите отдельное имя"));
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

    /**
     * Опечатка - когда все, кроме имени, совпадает с методом Object: boolean equal(Object other). Статический
     * equal(double x, double y) и int equal(ReferenceValue other) - свои методы с таким именем
     */
    private boolean hasSignatureOf(MethodDeclaration method, String expected) {
        if (method.isStatic()) {
            return false;
        }
        String returned = LocalTypes.typeName(method.getType());
        return switch (expected) {
            case EQUALS -> method.getParameters().size() == 1 && BOOLEAN.equals(returned);
            case HASH_CODE -> method.getParameters().isEmpty() && INT.equals(returned);
            case TO_STRING -> method.getParameters().isEmpty() && STRING.equals(returned);
            case COMPARE_TO -> method.getParameters().size() == 1 && INT.equals(returned);
            default -> false;
        };
    }

    public boolean callsEqualityHelper(MethodDeclaration method) {
        return method.findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> call.getNameAsString().equals(EQUALS) && call.getArguments().size() == 1
                        && call.getScope().map(scope -> scope.isThisExpr()).orElse(true));
    }

    public boolean resemblesEquals(MethodDeclaration method) {
        if (method.getParameters().size() != 1 || MethodCalls.overridesObjectEquals(method)) {
            return false;
        }
        String returned = LocalTypes.typeName(method.getType());
        return BOOLEAN.equals(returned) || "Boolean".equals(returned);
    }
}
