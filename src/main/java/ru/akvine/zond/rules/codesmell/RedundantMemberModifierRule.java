package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class RedundantMemberModifierRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.REDUNDANT_MEMBER_MODIFIER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет лишние модификаторы видимости и static в интерфейсах, вложенных типах и конструкторах enum";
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
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (TypeDeclaration<?> member : sourceFile.nodesOf(TypeDeclaration.class)) {
            if (!(member.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
                continue;
            }
            boolean insideInterface = owner.isAnnotationDeclaration()
                    || owner instanceof ClassOrInterfaceDeclaration enclosing && enclosing.isInterface();
            boolean implicitStatic = insideInterface || member.isEnumDeclaration() || member.isRecordDeclaration()
                    || member.isAnnotationDeclaration()
                    || member instanceof ClassOrInterfaceDeclaration type && type.isInterface();
            Optional<Modifier> redundant = member.getModifiers().stream()
                    .filter(modifier -> insideInterface && modifier.getKeyword() == Modifier.Keyword.PUBLIC
                            || implicitStatic && modifier.getKeyword() == Modifier.Keyword.STATIC)
                    .findFirst();
            redundant.ifPresent(modifier -> violations.add(violation(sourceFile, modifier,
                    "Для вложенного типа '" + member.getNameAsString() + "' модификатор "
                            + modifier.getKeyword().asString() + " действует и без явного указания")));
        }
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner && owner.isInterface()) {
                method.getModifiers().stream()
                        .filter(modifier -> modifier.getKeyword() == Modifier.Keyword.PUBLIC)
                        .findFirst()
                        .ifPresent(modifier -> violations.add(violation(sourceFile, modifier,
                                "Метод интерфейса '" + method.getNameAsString()
                                        + "' сохраняет публичную видимость без явного public")));
            }
        }
        for (ConstructorDeclaration constructor : sourceFile.nodesOf(ConstructorDeclaration.class)) {
            if (constructor.getParentNode().orElse(null) instanceof EnumDeclaration && constructor.isPrivate()) {
                violations.add(violation(sourceFile, constructor,
                        "Конструктор enum закрыт по умолчанию. Модификатор private можно опустить"));
            }
        }
        return violations;
    }
}
