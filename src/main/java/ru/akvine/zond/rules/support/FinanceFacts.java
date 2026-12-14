package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.expr.*;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

@UtilityClass
public class FinanceFacts {
    private static final Pattern NUMBER = Pattern.compile("-?\\d{1,20}(?:\\.\\d{1,15})?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern ROUNDING =
            Pattern.compile("(RoundingMode\\.)?(UP|DOWN|CEILING|FLOOR|HALF_UP|HALF_DOWN|HALF_EVEN)");

    public boolean decimal(MethodCallExpr c) {
        return "BigDecimal".equals(receiverType(c))
                || c.getScope()
                        .filter(v -> v instanceof ObjectCreationExpr o
                                && o.getType().getNameAsString().equals("BigDecimal"))
                        .isPresent();
    }

    public Optional<BigDecimal> amount(Expression value) {
        Expression e = LocalTypes.findInitializer(value).orElse(value);
        if (e instanceof ObjectCreationExpr o
                && o.getType().getNameAsString().equals("BigDecimal")
                && o.getArguments().size() == 1) {
            e = o.getArgument(0);
        }
        if (e instanceof MethodCallExpr call
                && named(call, "valueOf")
                && receiver(call).equals("BigDecimal")
                && call.getArguments().size() == 1) {
            e = call.getArgument(0);
        }
        String raw = literal(e);
        if (!NUMBER.matcher(raw).matches()) {
            return Optional.empty();
        }
        return Optional.of(new BigDecimal(raw));
    }

    private static final Pattern MONEY = Pattern.compile("Money|FastMoney|RoundedMoney|MonetaryAmount");

    public String currency(Expression value) {
        Expression e = LocalTypes.findInitializer(value).orElse(value);
        if (e instanceof MethodCallExpr call
                && named(call, "of")
                && MONEY.matcher(receiver(call)).matches()
                && call.getArguments().size() == 2) {
            String code = literal(call.getArgument(1));
            if (CURRENCY.matcher(code).matches()) {
                return code;
            }
        }
        return "";
    }

    public String rounding(MethodCallExpr c) {
        if (c.getArguments().isEmpty()) {
            return "";
        }
        String mode = literal(c.getArgument(c.getArguments().size() - 1));
        return ROUNDING.matcher(mode).matches() ? mode.replace("RoundingMode.", "") : "";
    }
}
