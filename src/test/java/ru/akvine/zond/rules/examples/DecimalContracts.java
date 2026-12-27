package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class DecimalContracts {
    private DecimalContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(795, """
                        import java.math.BigDecimal;
                        class Payment {
                            public long cents() {
                                BigDecimal price = new BigDecimal("14.59");
                                return price.longValue();
                            }
                        }
                        """,
                        "price.longValue()", "price.movePointRight(2).longValueExact()"),
                change(796, """
                        import java.math.BigDecimal;
                        import java.util.*;
                        class Ledger {
                            public boolean paid() {
                                Map<BigDecimal, String> history = new HashMap<>();
                                history.put(new BigDecimal("42.00"), "paid");
                                return history.containsKey(new BigDecimal("42.0"));
                            }
                        }
                        """,
                        "new BigDecimal(\"42.0\")", "new BigDecimal(\"42.0\").setScale(2)"),
                change(797, """
                        import java.math.BigDecimal;
                        class Quote {
                            public BigDecimal minimum() {
                                float price = 3.14f;
                                return BigDecimal.valueOf(price);
                            }
                        }
                        """,
                        "BigDecimal.valueOf(price)", "new BigDecimal(Float.toString(price))"),
                change(798, """
                        import java.math.BigDecimal;
                        class Commission {
                            public BigDecimal fallback() {
                                return new BigDecimal("10,50");
                            }
                        }
                        """,
                        "10,50", "10.50"),
                change(799, """
                        class Measurement {
                            public float limit(double input) {
                                if (input > Float.MAX_VALUE) { return Float.MAX_VALUE; }
                                if (input < Float.MIN_VALUE) { return Float.MIN_VALUE; }
                                return (float) input;
                            }
                        }
                        """,
                        "Float.MIN_VALUE", "-Float.MAX_VALUE"));
    }
}
