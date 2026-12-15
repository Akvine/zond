package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.SerializationTypes;

import java.util.ArrayList;
import java.util.List;

@Component
public class ReadResolveVisibilityRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.READ_RESOLVE_VISIBILITY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет недоступный наследникам readResolve в расширяемых классах Serializable";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (!method.getNameAsString().equals("readResolve") || !method.isPrivate() || method.isStatic()
                    || !method.getParameters().isEmpty() || !method.getType().isClassOrInterfaceType()
                    || !isObject(method.getType().asClassOrInterfaceType().getNameWithScope())
                    || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || owner.isInterface() || owner.isFinal() || owner.isPrivate()
                    || !owner.getConstructors().isEmpty() && owner.getConstructors().stream().allMatch(c -> c.isPrivate())
                    || !SerializationTypes.serializable(owner)) {
                continue;
            }
            violations.add(violation(sourceFile, method, "Приватный readResolve не вызывается при десериализации"
                    + " наследников " + owner.getNameAsString()
                    + ". Если им тоже нужно восстановить состояние, сделайте метод protected"));
        }
        return violations;
    }

    public boolean isObject(String type) {
        return "Object".equals(type) || "java.lang.Object".equals(type);
    }
}
