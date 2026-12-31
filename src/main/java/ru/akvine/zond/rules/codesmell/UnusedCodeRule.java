package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ImportUses;
import ru.akvine.zond.rules.support.PrivateMemberUses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class UnusedCodeRule extends AbstractRule {
    private static final String SERIAL_VERSION_UID = "serialVersionUID";

    private static final Set<String> FIELD_BINDINGS = Set.of(
            "Entity", "MappedSuperclass", "Embeddable", "ConfigurationProperties", "JsonAutoDetect", "Document");

    // Lombok генерирует код, который использует поля: геттеры, конструкторы, toString и т.п.
    private static final Set<String> LOMBOK_ANNOTATIONS = Set.of(
            "Data", "Value", "Getter", "Setter", "Builder", "SuperBuilder", "With", "ToString", "EqualsAndHashCode",
            "AllArgsConstructor", "RequiredArgsConstructor");

    @Override
    public String code() {
        return RuleCodes.UNUSED_CODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет неиспользуемые приватные поля и методы, параметры приватных методов и импорты";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        PrivateMemberUses uses = new PrivateMemberUses(sourceFile);
        IncompleteMethod fragment = IncompleteMethod.of(sourceFile.unit());

        for (ImportDeclaration item : ImportUses.unused(sourceFile)) {
            if (fragment.present() && (item.isAsterisk() || fragment.mentions(item.getName().getIdentifier()))) {
                continue;
            }
            violations.add(violation(sourceFile, item, "Неиспользуемый импорт '" + item.getNameAsString() + "'"));
        }

        // Аннотация на поле или методе означает, что им пользуется фреймворк, а не код
        for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
            if (!field.isPrivate() || !field.getAnnotations().isEmpty() || frameworkField(field)) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (SERIAL_VERSION_UID.equals(name) || uses.used(variable) || fragment.mentions(name)) {
                    continue;
                }
                if (!uses.written(variable)) {
                    violations.add(violation(sourceFile, variable, "Неиспользуемое приватное поле '" + name + "'"));
                } else if (!hasImplicitUse(field)) {
                    violations.add(violation(sourceFile, variable,
                            "В приватное поле '" + name + "' записывают значение, но чтений в доступном коде нет."
                                    + " Проверьте внешние обращения и сохраните побочные эффекты присваиваний.")
                            .withConfidence(Confidence.PROBABLE));
                }
            }
        }

        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (!PrivateMemberUses.candidate(method) || fragment.contains(method)) {
                continue;
            }

            if (uses.uncalled(method) && !fragment.mentions(method.getNameAsString())) {
                violations.add(violation(sourceFile, method,
                        "Неиспользуемый приватный метод '" + method.getNameAsString() + "'"));
                continue;
            }
            if (uses.checkParameters(method)) {
                reportUnusedParameters(sourceFile, method, uses, violations);
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // Только приватные методы: у остальных сигнатуру может диктовать интерфейс или родительский класс
    public void reportUnusedParameters(SourceFile sourceFile, MethodDeclaration method, PrivateMemberUses uses,
                                       List<Violation> violations) {
        if (method.getBody().isEmpty()) {
            return;
        }

        for (Parameter parameter : method.getParameters()) {
            if (!uses.used(parameter)) {
                violations.add(violation(sourceFile, parameter,
                        "Неиспользуемый параметр '" + parameter.getNameAsString() + "' приватного метода '"
                                + method.getNameAsString() + "'"));
            }
        }
    }

    public boolean hasImplicitUse(FieldDeclaration field) {
        // Запись volatile участвует в синхронизации, а стандартная сериализация читает поля без геттеров.
        return field.isVolatile() || !field.isStatic() && !field.isTransient()
                && field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && owner.getImplementedTypes().stream().anyMatch(type -> type.getNameAsString().equals("Serializable"));
    }

    public boolean frameworkField(FieldDeclaration field) {
        if (field.isStatic() || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
            return false;
        }
        return TestClasses.annotationNames(type).stream().anyMatch(LOMBOK_ANNOTATIONS::contains)
                || !field.isTransient() && Annotations.hasAny(type, FIELD_BINDINGS);
    }
}
