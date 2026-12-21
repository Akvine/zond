package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;

@Component
public class KeySetWithGetRule extends AbstractRule {
    private static final String KEY_SET = "keySet";
    private static final String GET = "get";

    @Override
    public String code() {
        return RuleCodes.KEY_SET_WITH_GET_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет обход keySet() с get() по каждому ключу вместо entrySet()";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(ForEachStmt.class).stream()
                .filter(this::getsValueByEachKey)
                .map(loop -> violation(sourceFile, loop, guidance(loop)))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private boolean getsValueByEachKey(ForEachStmt loop) {
        Expression iterable = Nodes.unwrap(loop.getIterable());
        if (!(iterable instanceof MethodCallExpr keys) || !keys.getNameAsString().equals(KEY_SET)
                || !keys.getArguments().isEmpty() || keys.getScope().isEmpty()) {
            return false;
        }
        Expression map = Nodes.unwrap(keys.getScope().get());
        VariableDeclarator key = loop.getVariable().getVariable(0);
        if (ConstantValues.isReassigned(key) || LocalTypes.findDeclaration(map)
                .filter(ConstantValues::isReassigned).isPresent()) {
            return false;
        }
        return loop.getBody().findFirst(MethodCallExpr.class, call -> GET.equals(call.getNameAsString())
                && call.getArguments().size() == 1
                && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == key
                && call.getScope().map(Nodes::unwrap).filter(map::equals).isPresent()).isPresent();
    }

    private String guidance(ForEachStmt loop) {
        Optional<Expression> wanted = exactKey(loop);
        if (wanted.isPresent()) {
            return "Для поиска одного ключа '" + wanted.get() + "' выполняется полный обход '" + loop.getIterable()
                    + "'. Проверьте возможность прямого get по нужному ключу с обработкой отсутствующего значения.";
        }
        return "При обходе '" + loop.getIterable() + "' значение повторно ищется по ключу."
                + " Рассмотрите entrySet(), если значение можно брать из текущей записи."
                + " При замене значения учитывайте момент обновления.";
    }

    private Optional<Expression> exactKey(ForEachStmt loop) {
        if (!loop.getBody().isBlockStmt() || loop.getBody().asBlockStmt().getStatements().isEmpty()
                || !(loop.getBody().asBlockStmt().getStatement(0) instanceof IfStmt guard)
                || guard.getElseStmt().isPresent() || !(guard.getCondition() instanceof UnaryExpr negative)
                || negative.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || !(negative.getExpression() instanceof MethodCallExpr equals)
                || !equals.getNameAsString().equals("equals") || equals.getArguments().size() != 1
                || equals.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != loop.getVariable().getVariable(0)) {
            return Optional.empty();
        }
        Statement reject = guard.getThenStmt();
        if (reject.isBlockStmt() && reject.asBlockStmt().getStatements().size() == 1) {
            reject = reject.asBlockStmt().getStatement(0);
        }
        Expression expected = Nodes.unwrap(equals.getArgument(0));
        boolean stable = expected.isLiteralExpr() || expected.isNameExpr() && LocalTypes.findDeclaration(expected)
                .filter(declaration -> !Nodes.isInside(declaration, loop) && !ConstantValues.isReassigned(declaration)).isPresent();
        return reject.isContinueStmt() && reject.asContinueStmt().getLabel().isEmpty() && stable
                ? Optional.of(expected) : Optional.empty();
    }
}
