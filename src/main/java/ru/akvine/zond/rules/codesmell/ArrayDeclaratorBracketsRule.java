package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithVariables;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.Type;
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
public class ArrayDeclaratorBracketsRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.ARRAY_DECLARATOR_BRACKETS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет скобки массива после имени вместо указания размерности у типа";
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
        for (ArrayType array : sourceFile.nodesOf(ArrayType.class)) {
            Node declaration = array.getParentNode().orElse(null);
            if (!singleDeclaration(declaration) || !bracketsAfterName(array)
                    || array.findFirst(AnnotationExpr.class).isPresent()) {
                continue;
            }
            violations.add(violation(sourceFile, declaration, "Квадратные скобки после имени "
                    + "можно перенести к типу массива, чтобы указать его размерность в одном месте"));
        }
        return violations;
    }

    public boolean bracketsAfterName(Type type) {
        while (type instanceof ArrayType dimension) {
            if (dimension.getOrigin() == ArrayType.Origin.NAME) {
                return true;
            }
            type = dimension.getComponentType();
        }
        return false;
    }

    public boolean singleDeclaration(Node declaration) {
        if (declaration instanceof VariableDeclarator variable) {
            // В записи int one, many[] перенос скобок к типу изменил бы тип первой переменной.
            return variable.getParentNode().orElse(null) instanceof NodeWithVariables<?> group
                    && group.getVariables().size() == 1;
        }
        return declaration instanceof Parameter || declaration instanceof MethodDeclaration;
    }
}
