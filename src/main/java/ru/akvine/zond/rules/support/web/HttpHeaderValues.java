package ru.akvine.zond.rules.support.web;

import java.time.LocalDateTime;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.Locale;
import java.util.regex.Pattern;

/** Статические значения заголовков. Поддерживаем обе старые формы HTTP-date, обязательные для получателя. */
public final class HttpHeaderValues {
    private static final Pattern DELAY = Pattern.compile("[0-9]+");
    private static final DateTimeFormatter DATE = DateTimeFormatter
            .ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter ASCTIME = DateTimeFormatter
            .ofPattern("EEE MMM d HH:mm:ss uuuu", Locale.US).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter RFC_850 = new DateTimeFormatterBuilder()
            .appendPattern("EEEE, dd-MMM-").appendValueReduced(ChronoField.YEAR, 2, 2, 1970)
            .appendPattern(" HH:mm:ss 'GMT'").toFormatter(Locale.US).withResolverStyle(ResolverStyle.STRICT);

    private HttpHeaderValues() {
    }

    public static boolean validRetryAfter(String header) {
        String value = header.strip();
        if (DELAY.matcher(value).matches()) {
            return true;
        }
        if (value.length() > 40 || value.isEmpty()) {
            return false;
        }
        if (value.endsWith(" GMT")) {
            return date(value, value.indexOf('-') < 0 ? DATE : RFC_850);
        }
        return date(value.replace("  ", " "), ASCTIME);
    }

    private static boolean date(String value, DateTimeFormatter format) {
        try {
            LocalDateTime.parse(value, format);
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    public static boolean wrongLength(String header, Long size) {
        if (header == null) {
            return false;
        }
        String value = header.strip();
        if (!DELAY.matcher(value).matches()) {
            return true;
        }
        if (size == null) {
            return false;
        }
        try {
            return Long.parseLong(value) != size;
        } catch (NumberFormatException tooLarge) {
            return true;
        }
    }
}
