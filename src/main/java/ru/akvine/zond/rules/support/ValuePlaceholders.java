package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.rules.files.ConfigKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Свойства, которые код читает через {@code @Value("${...}")}, и то, заданы ли они в файлах настроек.
 * Этим пользуются все правила, которые сверяют код с настройками, - чтобы понимать запись одинаково.
 */
@UtilityClass
public class ValuePlaceholders {
    private static final String VALUE = "Value";
    private static final String VALUE_MEMBER = "value";

    // DB_HOST, JAVA_HOME: переменная окружения, а не свойство из файла
    private static final Pattern ENVIRONMENT_VARIABLE = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    /**
     * @param key        ключ свойства
     * @param hasDefault после ключа через двоеточие задано значение по умолчанию
     */
    public record Placeholder(String key, boolean hasDefault) {
    }

    public boolean isValue(AnnotationExpr annotation) {
        return VALUE.equals(annotation.getName().getIdentifier())
                && AnnotationOrigin.matches(annotation, "org.springframework.beans.factory.annotation");
    }

    /**
     * @return текст аннотации в любой записи: {@code @Value("...")} и {@code @Value(value = "...")};
     * если он собран из констант, которых в коде не видно, - его литеральные части
     */
    public String textOf(AnnotationExpr annotation) {
        Optional<Expression> value = annotation.isSingleMemberAnnotationExpr()
                ? Optional.of(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                : Queries.member(annotation, VALUE_MEMBER);
        return value.flatMap(StringLiterals::textOf)
                .orElseGet(() -> annotation.findAll(StringLiteralExpr.class).stream()
                        .map(StringLiteralExpr::asString)
                        .collect(Collectors.joining()));
    }

    /**
     * @return все подстановки ${...} из аннотации, в порядке следования
     */
    public List<Placeholder> of(AnnotationExpr annotation) {
        return of(textOf(annotation));
    }

    /** Вложенный fallback разбирается только при выборе значения по умолчанию. */
    public List<Placeholder> of(String text) {
        if (text == null || !text.contains("${")) {
            return List.of();
        }
        List<Placeholder> values = new ArrayList<>();
        int cursor = 0;
        while (cursor < text.length()) {
            int open = text.indexOf("${", cursor);
            if (open < 0) {
                break;
            }
            int depth = 1;
            int separator = -1;
            cursor = open + 2;
            while (cursor < text.length() && depth > 0) {
                char next = text.charAt(cursor++);
                if (next == '{') {
                    depth++;
                } else if (next == '}') {
                    depth--;
                } else if (next == ':' && depth == 1 && separator < 0) {
                    separator = cursor - 1;
                }
            }
            if (depth != 0 || open > 0 && text.charAt(open - 1) == '\\') {
                continue;
            }
            String key = text.substring(open + 2, separator >= 0 ? separator : cursor - 1).trim();
            if (!key.isEmpty() && !key.contains("{")) {
                values.add(new Placeholder(key, separator >= 0));
            }
        }
        return values;
    }

    public boolean isEnvironmentVariable(String key) {
        return ENVIRONMENT_VARIABLE.matcher(key).matches();
    }

    /**
     * @return true, если свойство задано в файле само либо как набор вложенных: app.items[0], app.limits.max
     */
    public boolean isDefinedIn(String key, ConfigFile file) {
        String expected = ConfigKeys.normalize(key);
        return file.properties().stream()
                .map(property -> ConfigKeys.normalize(property.key()))
                .anyMatch(defined -> defined.equals(expected)
                        || defined.startsWith(expected + ".") || defined.startsWith(expected + "["));
    }
}
