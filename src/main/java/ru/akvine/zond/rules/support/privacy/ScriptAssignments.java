package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.support.privacy.InlineCredentials.Match;

import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Отделяет образец и замену sed. Нельзя считать всё от '=' до конца выражения одним значением. */
public final class ScriptAssignments {
    private static final Pattern SED = Pattern.compile("(?i)(?<![\\w.-])sed(?:\\h|$)");
    private static final Pattern EDIT_LINE = Pattern.compile(
            "(?:^|[\\s\"'])/((?:[^/\\\\\\r\\n]++|\\\\.)*+)/[aci]\\\\");
    private static final Pattern SUBSTITUTE = Pattern.compile("(?<![\\w.])s([/|#@;!~:%])");
    private static final Pattern VARIABLE = Pattern.compile(
            "(?i)^\\$(?:env:|script:|global:|local:)?[a-z_][\\w.-]*$|^%[\\w.-]+%$");

    private ScriptAssignments() {
    }

    public static boolean reference(String argument) {
        return argument.equalsIgnoreCase("new-object") || argument.equalsIgnoreCase("get-credential")
                || argument.equalsIgnoreCase("read-host") || VARIABLE.matcher(argument).matches();
    }

    public static void inspect(String text, Consumer<Match> matches) {
        int begin = 0;
        if (text.indexOf('s') >= 0 && SED.matcher(text).find()) {
            Matcher line = EDIT_LINE.matcher(text);
            while (line.find()) {
                fragment(text, begin, line.start(), false, matches);
                fragment(text, line.start(1), line.end(1), true, matches);
                begin = line.end();
            }
            Matcher substitute = SUBSTITUTE.matcher(text);
            while (substitute.find(begin)) {
                char delimiter = substitute.group(1).charAt(0);
                int pattern = substitute.end();
                int separator = boundary(text, pattern, delimiter);
                int end = separator < 0 ? -1 : boundary(text, separator + 1, delimiter);
                if (end < 0) {
                    break;
                }
                fragment(text, begin, substitute.start(), false, matches);
                fragment(text, pattern, separator, true, matches);
                fragment(text, separator + 1, end, true, matches);
                begin = end + 1;
            }
        }
        fragment(text, begin, text.length(), false, matches);
    }

    public static int boundary(String text, int start, char delimiter) {
        for (int i = start; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == delimiter) {
                return i;
            }
            if (current == '\n' || current == '\r') {
                return -1;
            }
            if (current == '\\') {
                i++;
            }
        }
        return -1;
    }

    public static void fragment(String text, int start, int end, boolean escaped, Consumer<Match> matches) {
        if (start >= end) {
            return;
        }
        if (start == 0 && end == text.length()) {
            InlineAssignments.pairs(text, matches);
            return;
        }
        String part = text.substring(start, end);
        if (escaped) {
            part = part.replace("\\.", ".").replace("\\\"", "\"").replace("\\'", "'").replace("\\/", "/");
        }
        // После снятия экранирования скрывается фрагмент целиком, смещения внутри него могли измениться.
        InlineAssignments.pairs(part, found -> matches.accept(escaped ? new Match(found.type(), start, end)
                : new Match(found.type(), start + found.start(), start + found.end())));
    }
}
