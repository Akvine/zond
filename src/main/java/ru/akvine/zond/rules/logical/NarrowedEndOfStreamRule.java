package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;
import ru.akvine.zond.rules.support.io.IoTypes;

@Component
public class NarrowedEndOfStreamRule extends EnterpriseRule {
    public NarrowedEndOfStreamRule() {
        super(RuleCodes.NARROWED_END_OF_STREAM_RULE_CODE,
                "Результат чтения сужен до проверки конца потока",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        scan.calls("read").filter(call -> call.getArguments().isEmpty() && IoTypes.source(call))
                .filter(call -> !TestClasses.isInside(call))
                .forEach(call -> Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                        .ifPresent(method -> check(scan, method, call)));
    }

    private void check(Review scan, MethodDeclaration method, MethodCallExpr read) {
        if (!(ValueOrigins.parent(read) instanceof CastExpr cast)) {
            return;
        }
        String type = cast.getType().asString();
        if (!type.equals("char") && !type.equals("byte")) {
            return;
        }
        ValueOrigins values = new ValueOrigins(method);
        for (BinaryExpr test : method.findAll(BinaryExpr.class)) {
            if (!comparison(test) || Nodes.isInNestedScope(test, method)) {
                continue;
            }
            boolean left = narrowed(test.getLeft(), cast, values);
            if (!left && !narrowed(test.getRight(), cast, values)) {
                continue;
            }
            long threshold = ValueOrigins.number(left ? test.getRight() : test.getLeft());
            if (threshold == -1 || threshold == 0 && checksSign(test, left)) {
                String reason = type.equals("char") ? "При приведении к char значение -1 станет 65535"
                        : "При приведении к byte значение 255 неотличимо от конца потока";
                scan.report(cast, reason + ". Сначала сравните результат read() типа int с -1");
                return;
            }
        }
    }

    private boolean narrowed(Expression side, CastExpr cast, ValueOrigins values) {
        Expression value = Nodes.unwrap(side);
        return value instanceof AssignExpr assignment && Nodes.unwrap(assignment.getValue()) == cast
                || values.source(value) == cast;
    }

    private boolean checksSign(BinaryExpr comparison, boolean left) {
        return switch (comparison.getOperator()) {
            case LESS, GREATER_EQUALS -> left;
            case GREATER, LESS_EQUALS -> !left;
            default -> false;
        };
    }

    private boolean comparison(BinaryExpr test) {
        return switch (test.getOperator()) {
            case EQUALS, NOT_EQUALS, LESS, GREATER, LESS_EQUALS, GREATER_EQUALS -> true;
            default -> false;
        };
    }
}
