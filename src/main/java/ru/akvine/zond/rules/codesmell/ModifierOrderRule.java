package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class ModifierOrderRule extends SyntaxRule {
    private static final Set<Modifier.Keyword> ACCESS = Set.of(Modifier.Keyword.PRIVATE,
            Modifier.Keyword.PROTECTED, Modifier.Keyword.PUBLIC);

    @Override
    public String code() {
        return RuleCodes.MODIFIER_ORDER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет порядок видимости относительно остальных модификаторов члена класса или типа";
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
        for (BodyDeclaration<?> member : sourceFile.nodesOf(BodyDeclaration.class)) {
            if (!(member instanceof NodeWithModifiers<?> declaration) || declaration.getModifiers().size() < 2) {
                continue;
            }
            Modifier first = declaration.getModifiers().get(0);
            if (ACCESS.contains(first.getKeyword())) {
                continue;
            }
            for (Modifier modifier : declaration.getModifiers()) {
                if (ACCESS.contains(modifier.getKeyword())) {
                    violations.add(violation(sourceFile, modifier, "По соглашению Java модификатор доступа "
                            + modifier.getKeyword().asString() + " ставят перед "
                            + first.getKeyword().asString()));
                    break;
                }
            }
        }
        return violations;
    }
}
