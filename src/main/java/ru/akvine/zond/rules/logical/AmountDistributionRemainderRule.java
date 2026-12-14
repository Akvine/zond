package ru.akvine.zond.rules.logical;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import java.math.BigDecimal;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

@Component
public class AmountDistributionRemainderRule extends EnterpriseRule {
    public AmountDistributionRemainderRule() {
        super(
                RuleCodes.AMOUNT_DISTRIBUTION_REMAINDER_RULE_CODE,
                "Равные округлённые выплаты в сумме отличаются от исходной величины",
                ErrorLevel.CRITICAL,
                ErrorType.LOGICAL,
                Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("divide")
                .filter(c -> c.getArguments().size() == 3
                        && c.getScope().isPresent()
                        && !FinanceFacts.rounding(c).isEmpty()
                        && FinanceFacts.decimal(c))
                .forEach(c -> {
                    BigDecimal total =
                            FinanceFacts.amount(c.getScope().orElseThrow()).orElse(null);
                    BigDecimal count = FinanceFacts.amount(c.getArgument(0)).orElse(null);
                    String scale = literal(c.getArgument(1));
                    if (total == null
                            || count == null
                            || count.scale() != 0
                            || count.compareTo(BigDecimal.ONE) <= 0
                            || !scale.matches("[0-9]")) {
                        return;
                    }
                    BigDecimal paid = total.divide(
                                    count,
                                    Integer.parseInt(scale),
                                    java.math.RoundingMode.valueOf(FinanceFacts.rounding(c)))
                            .multiply(count);
                    if (paid.compareTo(total) == 0) {
                        return;
                    }
                    assigned(c).ifPresent(part -> method(c).ifPresent(m -> {
                        for (ForStmt loop : m.findAll(ForStmt.class)) {
                            if (!before(c, loop)
                                    || loop.getCompare().isEmpty()
                                    || loop.getInitialization().size() != 1
                                    || loop.getUpdate().size() != 1
                                    || loop.findFirst(IfStmt.class).isPresent()) {
                                continue;
                            }
                            String var = loop.getInitialization()
                                    .get(0)
                                    .findFirst(VariableDeclarator.class)
                                    .filter(v -> v.getInitializer()
                                            .filter(i -> literal(i).equals("0"))
                                            .isPresent())
                                    .map(VariableDeclarator::getNameAsString)
                                    .orElse("");
                            if (var.isEmpty()
                                    || !loop.getCompare().get().toString().equals(var + " < " + count)
                                    || !loop.getUpdate()
                                            .get(0)
                                            .toString()
                                            .matches("(\\+\\+"
                                                    + Pattern.quote(var)
                                                    + "|"
                                                    + Pattern.quote(var)
                                                    + "\\+\\+)")) {
                                continue;
                            }
                            if (inside(loop)
                                    .anyMatch(v -> named(v, "pay", "transfer", "credit", "distribute")
                                            && v.getArguments().stream()
                                                    .anyMatch(a -> LocalTypes.findDeclaration(a)
                                                                    .orElse(null)
                                                            == part))) {
                                scan.report(
                                        c, "Получится " + paid + " из " + total + ". Проверьте распределение остатка");
                            }
                        }
                    }));
                });
    }
}
