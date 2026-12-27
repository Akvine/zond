package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Выбор конкретного клиента Spring Cloud и его настроек, в том числе старого префикса feign.client. */
public record FeignSettings(String service, String context, String path, SpringConditions settings,
                            boolean external, boolean custom) {
    private static final List<String> PREFIXES = List.of("spring.cloud.openfeign.client.config.", "feign.client.config.");
    private static final Set<String> TRANSPORT = Set.of("content-type", "accept", "content-length", "host",
            "user-agent", "connection", "accept-encoding");

    public static Optional<AnnotationExpr> declaration(ClassOrInterfaceDeclaration owner) {
        return owner.isInterface() ? Annotations.find(owner, "FeignClient")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.cloud.openfeign"))
                : Optional.empty();
    }

    public static FeignSettings read(AnnotationExpr annotation, SpringConditions settings, ProjectClasses classes) {
        String name = attribute(annotation, "name", settings, classes);
        if (name.isBlank()) {
            name = attribute(annotation, "value", settings, classes);
        }
        String id = attribute(annotation, "contextId", settings, classes);
        String context = (id.isBlank() ? name : id).toLowerCase(Locale.ROOT);
        String path = attribute(annotation, "path", settings, classes);
        String url = attribute(annotation, "url", settings, classes);
        boolean external = !url.isBlank() || configured(settings, context, "url");
        boolean custom = configured(settings, context, "contract") || Queries.member(annotation, "configuration").isPresent();
        return new FeignSettings(name.toLowerCase(Locale.ROOT), context, path, settings, external, custom);
    }

    public boolean local() {
        return !external && !custom && !service.isBlank() && !Mappings.dynamic(service) && !Mappings.dynamic(path)
                && !Mappings.dynamic(context);
    }

    public boolean provides(boolean header, String name) {
        if (header && TRANSPORT.contains(name)) {
            return true;
        }
        String property = header ? "defaultRequestHeaders." : "defaultQueryParameters.";
        return configured(settings, context, property + name) || configured(settings, context, "requestInterceptors");
    }

    /** Неизвестные переменные окружения сохраняются в адресе. Подставляем только однозначную настройку. */
    public static String resolve(String expression, SpringConditions settings) {
        int position = 0;
        StringBuilder result = new StringBuilder();
        int start;
        while ((start = expression.indexOf("${", position)) >= 0) {
            int end = expression.indexOf('}', start + 2);
            if (end < 0 || result.length() > 4096) {
                return expression;
            }
            String key = expression.substring(start + 2, end);
            int separator = key.indexOf(':');
            Optional<String> replacement = settings.setting(separator < 0 ? key : key.substring(0, separator));
            if (replacement.isEmpty()) {
                return expression;
            }
            result.append(expression, position, start).append(replacement.get());
            position = end + 1;
        }
        return position == 0 ? expression : result.append(expression, position, expression.length()).toString();
    }

    private static boolean configured(SpringConditions settings, String context, String option) {
        for (String id : List.of(context, "default")) {
            for (String prefix : PREFIXES) {
                if (!id.isBlank() && settings.hasSetting(prefix + id + "." + option)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String attribute(AnnotationExpr annotation, String key, SpringConditions settings,
                                    ProjectClasses classes) {
        Optional<Expression> expression = key.equals("value") && annotation.isSingleMemberAnnotationExpr()
                ? Optional.of(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                : Queries.member(annotation, key);
        if (expression.isEmpty()) {
            return "";
        }
        return Mappings.literal(expression.get(), classes).map(value -> resolve(value, settings)).orElse("<unknown>");
    }
}
