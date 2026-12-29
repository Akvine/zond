package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Свойства, которые код читает через {@code @Value("${...}")}, и то, заданы ли они в файлах настроек.
 * Этим пользуются все правила, которые сверяют код с настройками, - чтобы понимать запись одинаково.
 */
@UtilityClass
public class ValuePlaceholders {
    private static final String VALUE = "Value";
    private static final int MAX_DEPTH = 32;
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
    public String textOf(AnnotationExpr annotation, ProjectClasses classes) {
        return AnnotationValues.expressions(annotation, Set.of(VALUE_MEMBER)).stream().findFirst()
                .flatMap(value -> AnnotationValues.text(value, classes).or(() -> ConstantValues.evaluate(value)
                        .filter(String.class::isInstance).map(String.class::cast)))
                .orElseGet(() -> textOf(annotation));
    }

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

    /** Подстановки верхнего уровня. Здесь ещё неизвестно, понадобится ли резервное значение. */
    public List<Placeholder> of(String text) {
        if (text == null || !text.contains("${")) {
            return List.of();
        }
        return parts(text, 0, text.length()).stream()
                .map(part -> new Placeholder(part.key(), part.hasDefault())).toList();
    }

    /** Для сообщения сохраняем имя ключа, без содержимого резервного значения. */
    public record Required(String key, String fallbackFor) {
        public boolean nested() {
            return !fallbackFor.isEmpty();
        }
    }

    public record Part(String key, int fallbackStart, int end) {
        public boolean hasDefault() {
            return fallbackStart >= 0;
        }
    }

    /** Для неиспользуемых настроек учитываются все потенциально выбранные ключи, включая резервные. */
    public void references(String text, Consumer<String> reader) {
        references(text, 0, text.length(), 0, reader);
    }

    public void references(String text, int start, int end, int level, Consumer<String> reader) {
        if (level >= MAX_DEPTH) {
            return;
        }
        for (Part part : parts(text, start, end)) {
            reader.accept(part.key());
            if (part.hasDefault()) {
                references(text, part.fallbackStart(), part.end(), level + 1, reader);
            }
        }
    }

    public List<Required> required(String text, Predicate<String> available) {
        if (text == null || !text.contains("${")) {
            return List.of();
        }
        List<Required> values = new ArrayList<>();
        collect(text, 0, text.length(), "", 0, available, values);
        return values;
    }

    public void collect(String text, int start, int end, String parent, int level,
                        Predicate<String> available, List<Required> values) {
        if (level >= MAX_DEPTH) {
            return;
        }
        for (Part part : parts(text, start, end)) {
            if (!part.hasDefault()) {
                values.add(new Required(part.key(), parent));
            } else if (text.indexOf("${", part.fallbackStart(), part.end()) >= 0 && !available.test(part.key())) {
                collect(text, part.fallbackStart(), part.end(), part.key(), level + 1, available, values);
            }
        }
    }

    public List<Part> parts(String text, int start, int end) {
        List<Part> values = new ArrayList<>();
        int cursor = start;
        while (cursor < end) {
            int open = text.indexOf("${", cursor, end);
            if (open < 0) {
                break;
            }
            int depth = 1;
            int separator = -1;
            cursor = open + 2;
            while (cursor < end && depth > 0) {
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
                values.add(new Part(key, separator < 0 ? -1 : separator + 1, cursor - 1));
            }
        }
        return values;
    }

    public boolean isEnvironmentVariable(String key) {
        return ENVIRONMENT_VARIABLE.matcher(key).matches();
    }

    public boolean isDefinedIn(String key, ConfigFile file) {
        return file.properties().stream().anyMatch(property -> PropertyDefinitions.matches(key, property.key()));
    }
}
