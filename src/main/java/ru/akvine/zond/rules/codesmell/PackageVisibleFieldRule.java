package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.support.FieldStyle;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class PackageVisibleFieldRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.PACKAGE_VISIBLE_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет неявно доступные всему пакету массивы и разнородную видимость констант публичного класса";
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
        for (ClassOrInterfaceDeclaration owner : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (!owner.isPublic() || !FieldStyle.eligible(owner)) {
                continue;
            }
            List<FieldDeclaration> fields = owner.getFields();
            Set<String> published = new HashSet<>();
            for (FieldDeclaration field : fields) {
                if (field.isPublic() && isConstant(field)) {
                    published.add(family(field));
                }
            }
            for (FieldDeclaration field : fields) {
                if (field.isPrivate() || field.isProtected() || field.isPublic() || !FieldStyle.eligible(field)) {
                    continue;
                }
                VariableDeclarator variable = field.getVariable(0);
                if (variable.getType().isArrayType()) {
                    violations.add(violation(sourceFile, variable, "Массив '" + variable.getNameAsString()
                            + "' доступен для изменения из всего пакета. Проверьте, нужна ли такая видимость"));
                } else if (isConstant(field) && published.contains(family(field))) {
                    violations.add(violation(sourceFile, variable, "Константа '" + variable.getNameAsString()
                            + "' видна только в пакете. Проверьте её видимость рядом с публичными константами той же группы"));
                }
            }
        }
        return violations;
    }

    public boolean isConstant(FieldDeclaration field) {
        return field.isStatic() && field.isFinal() && field.getVariables().size() == 1
                && field.getElementType().isPrimitiveType() && field.getVariable(0).getNameAsString().indexOf('_') > 0;
    }

    public String family(FieldDeclaration field) {
        String name = field.getVariable(0).getNameAsString();
        return field.getElementType().asString() + "." + name.substring(0, name.indexOf('_'));
    }
}
