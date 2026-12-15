package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.SimpleName;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.PrivateMemberUses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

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
        CompilationUnit unit = sourceFile.unit();
        List<Violation> violations = new ArrayList<>();

        PrivateMemberUses uses = new PrivateMemberUses(sourceFile);

        for (ImportDeclaration importDeclaration : unit.getImports()) {
            if (!importDeclaration.isAsterisk() && !isImportUsed(sourceFile, importDeclaration)) {
                violations.add(violation(sourceFile, importDeclaration,
                        "Неиспользуемый импорт '" + importDeclaration.getNameAsString() + "'"));
            }
        }

        // Аннотация на поле или методе означает, что им пользуется фреймворк, а не код
        for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
            if (!field.isPrivate() || !field.getAnnotations().isEmpty() || frameworkField(field)) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (SERIAL_VERSION_UID.equals(name) || uses.used(variable)) {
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
            if (!PrivateMemberUses.candidate(method)) {
                continue;
            }

            if (uses.uncalled(method)) {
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

    // Импорт используется, если его простое имя встречается в коде либо в комментарии ({@link Type})
    private boolean isImportUsed(SourceFile sourceFile, ImportDeclaration importDeclaration) {
        CompilationUnit unit = sourceFile.unit();
        String name = importDeclaration.getName().getIdentifier();

        boolean usedInCode = sourceFile.nodesOf(SimpleName.class).stream()
                .anyMatch(simpleName -> simpleName.getIdentifier().equals(name));
        if (usedInCode || isUsedAsQualifier(sourceFile, name)) {
            return true;
        }

        Pattern word = Pattern.compile("\\b" + Pattern.quote(name) + "\\b");
        return unit.getAllComments().stream().map(Comment::getContent).anyMatch(text -> word.matcher(text).find());
    }

    // Имена аннотаций и составные имена (Outer.Inner) хранятся как Name, а не SimpleName
    private boolean isUsedAsQualifier(SourceFile sourceFile, String name) {
        for (Name qualified : sourceFile.nodesOf(Name.class)) {
            if (isPartOfHeader(qualified)) {
                continue;
            }
            for (Name part = qualified; part != null; part = part.getQualifier().orElse(null)) {
                if (part.getIdentifier().equals(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Имя самого пакета и импорта - заголовок; аннотация пакета в package-info.java (@NullMarked package ...) - код
    private boolean isPartOfHeader(Name name) {
        Node current = name.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof AnnotationExpr) {
                return false;
            }
            if (current instanceof ImportDeclaration || current instanceof PackageDeclaration) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }
}
