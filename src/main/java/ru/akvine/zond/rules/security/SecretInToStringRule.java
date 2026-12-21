package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LombokEntityMethods;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.Secrets;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class SecretInToStringRule extends AbstractRule implements ProjectRule {
    private static final String TO_STRING = LombokEntityMethods.STRING;
    // Lombok включает в toString все поля класса
    private static final Set<String> TO_STRING_GENERATORS = Set.of("Data", "ToString", "Value");

    @Override
    public String code() {
        return RuleCodes.SECRET_IN_TO_STRING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет пароли и токены, которые попадают в toString()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProtectedProperties properties = ProtectedProperties.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        return sourceFiles.stream().flatMap(file -> check(file, properties, classes).stream()).toList();
    }

    private List<Violation> check(SourceFile sourceFile, ProtectedProperties properties, ProjectClasses classes) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            boolean generated = generated(type);
            Set<String> printed = generated ? LombokEntityMethods.includedFields(type, TO_STRING) : new HashSet<>();
            for (MethodDeclaration method : type.getMethods()) {
                if (LombokEntityMethods.implementsMethod(method, TO_STRING)
                        || generated && LombokEntityMethods.marked(method, TO_STRING, "Include")) {
                    collectFields(method, printed);
                }
            }
            if (printed.isEmpty()) {
                continue;
            }
            for (FieldDeclaration field : type.getFields()) {
                for (VariableDeclarator variable : field.getVariables()) {
                    String name = variable.getNameAsString();
                    if (!printed.contains(name) || !Secrets.isSecretName(name)) {
                        continue;
                    }
                    // Поле, в которое кладут только хеш или шифртекст, в toString() секрет не раскроет
                    boolean isProtected = properties.isProtected(Optional.of(type.getNameAsString()), name);
                    // boolean hasSecrets, int passwordLength - флаг или число, а не сам секрет
                    boolean isFlag = variable.getType().isPrimitiveType()
                            || variable.getType().isClassOrInterfaceType() && variable.getType().asClassOrInterfaceType().isBoxedType();
                    if (!isProtected && !isFlag && !excludesNestedSecrets(variable, classes)) {
                        String advice = generated ? "Уточните состав полей через @ToString.Exclude."
                                : "Проверьте возвращаемую строку и маскируйте чувствительные значения.";
                        violations.add(violation(sourceFile, variable, "Поле '" + name + "' используется в toString() класса '"
                                + type.getNameAsString() + "' и может попасть в журналы. " + advice));
                    }
                }
            }
        }
        return violations;
    }

    // О том, что поле хранит секрет, говорит только его имя
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    private boolean generated(ClassOrInterfaceDeclaration type) {
        return type.getAnnotations().stream()
                .filter(annotation -> TO_STRING_GENERATORS.contains(annotation.getName().getIdentifier()))
                .anyMatch(annotation -> AnnotationOrigin.matches(annotation, "lombok"))
                && LombokEntityMethods.generated(type, TO_STRING);
    }

    private boolean excludesNestedSecrets(VariableDeclarator variable, ProjectClasses classes) {
        if (!variable.getType().isClassOrInterfaceType()) {
            return false;
        }
        ClassOrInterfaceDeclaration nested = classes.resolve(variable.getType().asClassOrInterfaceType()).orElse(null);
        if (nested == null || !generated(nested) || !nested.getExtendedTypes().isEmpty()
                || !classes.subclasses(nested).isEmpty()
                || nested.getMethods().stream().anyMatch(method -> LombokEntityMethods.marked(method, TO_STRING, "Include"))) {
            return false;
        }
        Set<String> printed = LombokEntityMethods.includedFields(nested, TO_STRING);
        boolean excluded = false;
        for (FieldDeclaration field : nested.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            for (VariableDeclarator member : field.getVariables()) {
                String name = member.getNameAsString();
                if (printed.contains(name)) {
                    String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
                    if (Secrets.isSecretName(name) || !nested.getMethodsByName(getter).isEmpty()
                            || !member.getType().isPrimitiveType() && !LocalTypes.typeName(member.getType()).equals("String")) {
                        return false;
                    }
                } else if (Secrets.isSecretName(name)) {
                    excluded = true;
                }
            }
        }
        return excluded;
    }

    private void collectFields(MethodDeclaration method, Set<String> used) {
        for (NameExpr name : method.findAll(NameExpr.class)) {
            addField(name, used);
        }
        for (FieldAccessExpr access : method.findAll(FieldAccessExpr.class)) {
            addField(access, used);
        }
        method.findAll(MethodCallExpr.class).stream()
                .filter(call -> call.getScope().isEmpty() || call.getScope().get().isThisExpr())
                .flatMap(call -> PropertyAccess.readProperty(call).stream())
                .forEach(used::add);
    }

    private void addField(Expression expression, Set<String> used) {
        if (LocalTypes.findDeclaration(expression).orElse(null) instanceof VariableDeclarator member
                && member.getParentNode().orElse(null) instanceof FieldDeclaration) {
            used.add(member.getNameAsString());
        }
    }
}
