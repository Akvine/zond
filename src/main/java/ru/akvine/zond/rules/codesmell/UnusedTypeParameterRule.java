package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.TypeParameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class UnusedTypeParameterRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.UNUSED_TYPE_PARAMETER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет, где объявленный параметр типа не участвует в сигнатуре или реализации";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<TypeParameter> parameters = sourceFile.nodesOf(TypeParameter.class);
        if (parameters.isEmpty()) {
            return List.of();
        }
        Set<String> names = new HashSet<>();
        for (TypeParameter parameter : parameters) {
            names.add(parameter.getNameAsString());
        }

        // Для <T> в методе и <T> у класса важны разные объявления, даже если их AST совпадают.
        Set<TypeParameter> used = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassOrInterfaceType reference : sourceFile.nodesOf(ClassOrInterfaceType.class)) {
            String name = reference.getNameAsString();
            if (reference.getScope().isEmpty() && names.contains(name)) {
                LibraryTypes.parameter(reference, name).ifPresent(used::add);
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (TypeParameter parameter : parameters) {
            if (!used.contains(parameter) && reportable(parameter)) {
                violations.add(violation(sourceFile, parameter, "Параметр типа '" + parameter.getNameAsString()
                        + "' не встречается в объявлении и его теле. Перед удалением проверьте, "
                        + "не служит ли он маркером для клиентов API"));
            }
        }
        return violations;
    }

    public boolean reportable(TypeParameter parameter) {
        if (!parameter.getAnnotations().isEmpty()) {
            return false;
        }
        Node owner = parameter.getParentNode().orElse(null);
        if (owner instanceof TypeDeclaration<?> declaration) {
            // Пустой тип часто служит маркером для вызывающего кода.
            return !declaration.getMembers().isEmpty();
        }
        return owner instanceof MethodDeclaration method && !method.isAnnotationPresent("Override");
    }
}
