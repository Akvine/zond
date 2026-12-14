package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.LinkedHashSet;
import java.util.regex.Pattern;
import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class InvalidStateTransitionRule extends EnterpriseRule {
    private static final Pattern STATE = Pattern.compile("[A-Z][A-Z_0-9]*");

    public InvalidStateTransitionRule() {
        super(RuleCodes.INVALID_STATE_TRANSITION_RULE_CODE,
                "Переход статуса противоречит явному списку разрешённых переходов",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("setStatus", "setState")
                .filter(c -> c.getArguments().size() == 1)
                .forEach(
                        c ->
                                c.findAncestor(IfStmt.class)
                                        .filter(branch -> Nodes.isInside(c, branch.getThenStmt()))
                                        .map(IfStmt::getCondition)
                                        .filter(Expression::isBinaryExpr)
                                        .map(Expression::asBinaryExpr)
                                        .filter(
                                                b ->
                                                        b.getOperator()
                                                                        == BinaryExpr.Operator
                                                                                .EQUALS
                                                                && b.getLeft()
                                                                        instanceof
                                                                        MethodCallExpr read
                                                                && read.getNameAsString()
                                                                        .equals(
                                                                                "g"
                                                                                        + c.getNameAsString()
                                                                                                .substring(
                                                                                                        1))
                                                                && sameReceiver(c, read))
                                        .ifPresent(
                                                b -> {
                                                    String from = state(ref(b.getRight()));
                                                    String to = state(ref(c.getArgument(0)));
                                                    if (from.isEmpty() || to.isEmpty()) {
                                                        return;
                                                    }
                                                    Set<String> allowed = new LinkedHashSet<>();
                                                    method(c)
                                                            .ifPresent(
                                                                    m ->
                                                                            m
                                                                                    .getAnnotations()
                                                                                    .stream()
                                                                                    .filter(
                                                                                            a ->
                                                                                                    a.getName()
                                                                                                                    .getIdentifier()
                                                                                                                    .equals(
                                                                                                                            "AllowedTransition")
                                                                                                            && state(
                                                                                                                            member(
                                                                                                                                    a,
                                                                                                                                    "from"))
                                                                                                                    .equals(
                                                                                                                            from))
                                                                                    .map(
                                                                                            a ->
                                                                                                    state(
                                                                                                            member(
                                                                                                                    a,
                                                                                                                    "to")))
                                                                                    .filter(
                                                                                            s ->
                                                                                                    !s
                                                                                                            .isEmpty())
                                                                                    .forEach(
                                                                                            allowed
                                                                                                    ::add));
                                                    for (String item : transitions.split(",")) {
                                                        String[] pair = item.trim().split("->");
                                                        if (pair.length == 2
                                                                && pair[0].equals(
                                                                        receiverType(c)
                                                                                + "."
                                                                                + from)
                                                                && !state(pair[1]).isEmpty()) {
                                                            allowed.add(state(pair[1]));
                                                        }
                                                    }
                                                    if (!allowed.isEmpty()
                                                            && !allowed.contains(to)) {
                                                        scan.report(
                                                                c,
                                                                from
                                                                        + " → "
                                                                        + to
                                                                        + ". Разрешены "
                                                                        + allowed);
                                                    }
                                                }));
    }

    @Value("${zond.transitions:}")
    private String transitions = "";

    private String state(String raw) {
        String name = raw.substring(raw.lastIndexOf('.') + 1);
        return STATE.matcher(name).matches() ? name : "";
    }
}
