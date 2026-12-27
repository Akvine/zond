package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class TimeContracts {
    private TimeContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(785, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public Instant restore(Instant time) {
                                long seconds = time.getEpochSecond();
                                return Instant.ofEpochMilli(seconds);
                            }
                        }
                        """,
                        "ofEpochMilli", "ofEpochSecond"),
                change(786, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public double seconds(Duration time) {
                                int rest = time.toMillisPart();
                                return Double.parseDouble("0." + rest);
                            }
                        }
                        """,
                        "Double.parseDouble(\"0.\" + rest)", "rest / 1000.0"),
                change(787, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public long totalHours(Duration interval) {
                                return interval.toHoursPart();
                            }
                        }
                        """,
                        "toHoursPart", "toHours"),
                change(788, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public Duration secondsPart(Duration interval) {
                                int seconds = 0;
                                if (interval.toSecondsPart() > 0) {
                                    seconds = interval.toSecondsPart();
                                }
                                return Duration.ofSeconds(seconds);
                            }
                        }
                        """,
                        "> 0", "!= 0"),
                change(789, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public boolean isDate(String input) {
                                DateTimeFormatter format = DateTimeFormatter.ofPattern("uuuu-MM-dd");
                                try {
                                    LocalDate.parse(input, format);
                                    return true;
                                } catch (DateTimeParseException ex) {
                                    return false;
                                }
                            }
                        }
                        """,
                        "ofPattern(\"uuuu-MM-dd\")", "ofPattern(\"uuuu-MM-dd\").withResolverStyle(ResolverStyle.STRICT)"),
                change(790, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public LocalDate date(String input) {
                                DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyy-MM-dd")
                                        .withResolverStyle(ResolverStyle.STRICT);
                                return LocalDate.parse(input, format);
                            }
                        }
                        """,
                        "yyyy", "uuuu"),
                change(791, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public Instant end() {
                                return Instant.parse("2026-03-01T04:30:00");
                            }
                        }
                        """,
                        "04:30:00", "04:30:00Z"),
                change(792, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public long days(LocalDate start, LocalDate end) {
                                return Duration.between(start, end).toDays();
                            }
                        }
                        """,
                        "Duration.between(start, end).toDays()", "ChronoUnit.DAYS.between(start, end)"),
                change(793, """
                        import java.time.*;
                        import java.time.format.*;
                        import java.time.temporal.ChronoUnit;
                        class InvoiceTime {
                            public ZonedDateTime due() {
                                LocalDateTime value = LocalDateTime.of(2024, 3, 31, 2, 30);
                                return value.atZone(ZoneId.of("Europe/Paris"));
                            }
                        }
                        """,
                        ", 2, 30", ", 3, 30"),
                change(794, """
                        import java.text.*;
                        class UserBirthday {
                            public boolean isDate(String value) {
                                SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd");
                                parser.setLenient(true);
                                try {
                                    parser.parse(value);
                                    return true;
                                } catch (ParseException failure) {
                                    return false;
                                }
                            }
                        }
                        """,
                        "setLenient(true)", "setLenient(false)"));
    }
}
