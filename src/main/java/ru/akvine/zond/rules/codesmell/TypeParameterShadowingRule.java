package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.TypeParameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.util.ArrayList;
import java.util.List;

@Component
public class TypeParameterShadowingRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.TYPE_PARAMETER_SHADOWING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное объявление параметра типа, скрывающее параметр внешнего класса или метода";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (TypeParameter parameter : sourceFile.nodesOf(TypeParameter.class)) {
            Node declaration = parameter.getParentNode().orElse(null);
            if (declaration != null && shadows(parameter.getNameAsString(), declaration)) {
                violations.add(violation(sourceFile, parameter, "Новый параметр типа '" + parameter.getNameAsString()
                        + "' скрывает одноимённый параметр внешнего объявления. Различите их имена"));
            }
        }
        return violations;
    }

    public boolean shadows(String name, Node declaration) {
        for (Node scope = declaration; scope != null; scope = scope.getParentNode().orElse(null)) {
            if (scope != declaration && scope instanceof NodeWithTypeParameters<?> generic
                    && generic.getTypeParameters().stream().anyMatch(type -> type.getNameAsString().equals(name))) {
                return true;
            }
            if (staticBoundary(scope)) {
                break;
            }
        }
        return false;
    }

    public boolean staticBoundary(Node scope) {
        if (scope instanceof ClassOrInterfaceDeclaration type) {
            return type.isStatic() || type.isInterface()
                    || type.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner && owner.isInterface();
        }
        return scope instanceof TypeDeclaration<?> || scope instanceof MethodDeclaration method && method.isStatic()
                || scope instanceof InitializerDeclaration block && block.isStatic();
    }
}
