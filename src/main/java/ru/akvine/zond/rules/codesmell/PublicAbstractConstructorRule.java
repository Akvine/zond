package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.util.ArrayList;
import java.util.List;

@Component
public class PublicAbstractConstructorRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.PUBLIC_ABSTRACT_CONSTRUCTOR_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет открытые конструкторы абстрактных классов";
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
        List<Violation> violations = new ArrayList<>();
        for (ConstructorDeclaration constructor : sourceFile.nodesOf(ConstructorDeclaration.class)) {
            if (!constructor.isPublic() || !constructor.getAnnotations().isEmpty()
                    || !(constructor.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || !owner.isAbstract() || !owner.getAnnotations().isEmpty()) {
                continue;
            }
            violations.add(violation(sourceFile, constructor.getName(),
                    "У абстрактного класса '" + owner.getNameAsString()
                            + "' конструктор доступен всем. Если фреймворкам не нужен public,"
                            + " для наследников достаточно protected"));
        }
        return violations;
    }
}
