package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

@Component
public class ExplicitNullPointerExceptionRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.EXPLICIT_NULL_POINTER_EXCEPTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет выброс NullPointerException без пояснения при проверке аргумента";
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
        for (IfStmt branch : sourceFile.nodesOf(IfStmt.class)) {
            if (!(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test)
                    || test.getOperator() != BinaryExpr.Operator.EQUALS) {
                continue;
            }
            NameExpr argument = checkedParameter(test);
            if (argument == null) {
                continue;
            }
            Statement body = branch.getThenStmt();
            if (body.isBlockStmt() && body.asBlockStmt().getStatements().size() == 1) {
                body = body.asBlockStmt().getStatement(0);
            }
            if (body instanceof ThrowStmt exit && unexplainedNullPointer(exit)) {
                violations.add(violation(sourceFile, exit, "NullPointerException без сообщения скрывает имя "
                        + "аргумента '" + argument.getNameAsString() + "'. Укажите его в сообщении или "
                        + "используйте Objects.requireNonNull с пояснением, сохранив тип исключения"));
            }
        }
        return violations;
    }

    public NameExpr checkedParameter(BinaryExpr test) {
        Expression left = Nodes.unwrap(test.getLeft());
        Expression right = Nodes.unwrap(test.getRight());
        if (!left.isNullLiteralExpr() && !right.isNullLiteralExpr()) {
            return null;
        }
        Expression value = left.isNullLiteralExpr() ? right : left;
        if (value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter) {
            return name;
        }
        return null;
    }

    public boolean unexplainedNullPointer(ThrowStmt exit) {
        if (!(Nodes.unwrap(exit.getExpression()) instanceof ObjectCreationExpr error)
                || !error.getType().getNameAsString().equals("NullPointerException")
                || error.getAnonymousClassBody().isPresent() || error.getArguments().size() > 1) {
            return false;
        }
        if (!error.getArguments().isEmpty()) {
            Expression message = Nodes.unwrap(error.getArgument(0));
            if (!message.isNullLiteralExpr() && !(message.isStringLiteralExpr()
                    && message.asStringLiteralExpr().asString().isBlank())) {
                return false;
            }
        }
        return LibraryTypes.isType(error.getType(), "java.lang.NullPointerException");
    }
}
