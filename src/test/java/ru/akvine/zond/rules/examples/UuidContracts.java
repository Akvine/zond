package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class UuidContracts {
    private UuidContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(1220, """
                        import java.util.UUID;
                        import com.github.f4b6a3.uuid.UuidCreator;
                        class Invoice {
                            public Object read() {
                                return UuidCreator.getTimeOrderedEpoch().timestamp();
                            }
                        }
                        """,
                        "getTimeOrderedEpoch()", "getTimeBased()"),
                change(1221, """
                        import java.util.UUID;
                        class Invoice {
                            public Object read() {
                                return UUID.fromString(UUID.randomUUID().toString().replace("-", ""));
                            }
                        }
                        """,
                        ".replace(\"-\", \"\")", ""),
                change(1222, """
                        import java.util.UUID;
                        class Invoice {
                            public Object read() {
                                return UUID.randomUUID().variant() == 4;
                            }
                        }
                        """,
                        "variant()", "version()"),
                change(1223, """
                        import java.util.UUID;
                        import java.time.Instant;
                        class Invoice {
                            public Object read() {
                                return Instant.ofEpochSecond(UUID.fromString("019065f6-ee16-7f6d-8be8-e81b8dfbb841").getMostSignificantBits() >>> 16);
                            }
                        }
                        """,
                        "ofEpochSecond", "ofEpochMilli"),
                change(1224, """
                        import java.util.UUID;
                        class Invoice {
                            public Object read() {
                                return UUID.ofEpochMillis(1L << 48);
                            }
                        }
                        """,
                        "1L << 48", "(1L << 48) - 1"),
                change(1225, """
                        import java.util.UUID;
                        import java.time.Instant;
                        class Invoice {
                            public Object read() {
                                return UUID.ofEpochMillis(Instant.now().getEpochSecond());
                            }
                        }
                        """,
                        "getEpochSecond()", "toEpochMilli()"));
    }
}
