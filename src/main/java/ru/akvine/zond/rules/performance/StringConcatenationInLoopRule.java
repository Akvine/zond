package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class StringConcatenationInLoopRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.STRING_CONCATENATION_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет накопление строки конкатенацией в цикле";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (AssignExpr assign : sourceFile.nodesOf(AssignExpr.class)) {
            if (!assign.getTarget().isNameExpr() || Nodes.enclosingLoop(assign).isEmpty()) {
                continue;
            }
            String name = assign.getTarget().asNameExpr().getNameAsString();
            Node declaration = LocalTypes.findDeclaration(assign, name).orElse(null);
            if (declaration == null || LibraryTypes.declarationType(declaration)
                    .filter(type -> LibraryTypes.compatible(type, "java.lang.String")).isEmpty()
                    || !isAccumulation(assign, declaration) || ConstantValues.isUnreachable(assign, null)
                    || Loops.endsIteration(assign)) {
                continue;
            }
            if (growsAcrossIterations(assign, declaration)) {
                violations.add(violation(sourceFile, assign,
                        "Строка '" + name + "' накапливается в цикле. Копирование предыдущего результата на каждом"
                                + " шаге может стоить O(N²). Используйте один StringBuilder на весь обход."));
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
        return ErrorType.PERFORMANCE;
    }

    public static boolean isAccumulation(AssignExpr assign, Node declaration) {
        if (assign.getOperator() == AssignExpr.Operator.PLUS) {
            return !StringGrowth.empty(assign.getValue());
        }
        return assign.getOperator() == AssignExpr.Operator.ASSIGN
                && StringGrowth.copies(assign.getValue(), declaration, true);
    }

    public static boolean growsAcrossIterations(AssignExpr assign, Node declaration) {
        Node loop = Nodes.enclosingLoop(assign).orElse(null);
        while (loop != null && Loops.isDeclaredOutside(loop, declaration)) {
            if (resetBefore(assign, declaration, loop)) {
                return false;
            }
            if (!IterationBounds.isSmallIteration(loop)) {
                return true;
            }
            loop = Nodes.enclosingLoop(loop).orElse(null);
        }
        return false;
    }

    public static boolean resetBefore(AssignExpr usage, Node declaration, Node loop) {
        return loop.findFirst(AssignExpr.class, write -> write.getOperator() == AssignExpr.Operator.ASSIGN
                && write.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(usage, block) && Evidence.before(write, usage)
                && LocalTypes.findDeclaration(write.getTarget()).orElse(null) == declaration
                && (StringGrowth.empty(write.getValue()) || write.getValue().isStringLiteralExpr())).isPresent();
    }
}
