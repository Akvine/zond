package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.routes.VersionSettings.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Вычисляется один раз на модуль. Диагностика хранит место настройки или аннотации, которая влияет на выбор. */
public final class ApiVersionAnalysis {
    public enum Kind {
        FORMAT, RESOLVER, REQUIRED, SEGMENT, SUPPORTED
    }

    public record Problem(Kind kind, Value site, String message) {
    }

    private final List<Problem> problems = new ArrayList<>();
    private final Set<Node> checked = Collections.newSetFromMap(new IdentityHashMap<>());
    private final VersionSettings settings;
    private final ProjectClasses classes;
    private final SpringConditions conditions;
    private boolean missingReported;

    private ApiVersionAnalysis(Review scan) {
        settings = VersionSettings.read(scan);
        classes = scan.classes();
        conditions = SpringConditions.of(scan.context());
        configuration();
        scan.methods().filter(method -> !method.getAnnotations().isEmpty() && !ExecutionSources.test(method))
                .forEach(this::method);
        if (!missingReported && settings.missingResolver() && settings.configured() != null) {
            missing(settings.configured());
        }
        checked.clear();
    }

    public static void inspect(Review scan, Kind kind) {
        ApiVersionAnalysis analysis = scan.context().indexes().module(ApiVersionAnalysis.class,
                () -> new ApiVersionAnalysis(scan));
        for (Problem problem : analysis.problems) {
            if (problem.kind() == kind) {
                problem.site().report(scan, problem.message());
            }
        }
    }

    private void configuration() {
        for (Value segment : settings.segments()) {
            if (index(segment).filter(number -> number < 0).isPresent()) {
                problems.add(new Problem(Kind.SEGMENT, segment, "Индекс сегмента пути не может быть отрицательным."
                        + " Первый сегмент имеет номер 0"));
            }
        }
        if (settings.declaringDefaultAndRequired()) {
            problems.add(new Problem(Kind.REQUIRED, settings.required(), "Уберите требование версии в каждом запросе"
                    + " или удалите версию по умолчанию. Эти параметры исключают друг друга"));
        }
        if (!settings.standardParser() || !settings.hasResolver()) {
            return;
        }
        if (settings.fallback() != null) {
            format(settings.fallback(), false);
        }
        for (Value supported : settings.supported()) {
            format(supported, false);
        }
    }

    private void method(MethodDeclaration method) {
        AnnotationExpr mapping = Mappings.find(method).orElse(null);
        if (mapping == null || !active(method)) {
            return;
        }
        Value inherited = MappedRoutes.type(method).map(this::version).orElse(null);
        Value own = version(mapping);
        Value version = own == null ? inherited : own;
        if (version == null) {
            return;
        }
        if (settings.missingResolver()) {
            missing(version);
            return;
        }
        if (!settings.standardParser() || !settings.hasResolver() || !version.known()) {
            return;
        }
        if (inherited != null && checked.add(inherited.node())) {
            format(inherited, true);
        }
        if (own != null && checked.add(own.node())) {
            format(own, true);
        }
        if (ApiVersions.semantic(version.text(), true).isEmpty()) {
            return;
        }
        if (settings.restricted() && settings.supported().stream()
                .noneMatch(item -> accepts(version.text(), item.text()))) {
            problems.add(new Problem(Kind.SUPPORTED, Value.source(version.text(), mapping),
                    "Автоматическое определение версий отключено. Для обработчика '" + method.getNameAsString()
                    + "' с версией " + version.text() + " нет подходящей версии в списке поддерживаемых"));
            return;
        }
        checkPath(method, mapping, version);
    }

    private boolean active(MethodDeclaration method) {
        if (conditions.match(method) != SpringConditions.Match.YES) {
            return false;
        }
        return method.getParentNode().filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast)
                .filter(type -> conditions.match(type) == SpringConditions.Match.YES).isPresent();
    }

    private Value version(AnnotationExpr mapping) {
        List<Expression> attributes = Mappings.attributes(mapping, "version");
        if (attributes.size() != 1) {
            return null;
        }
        Expression argument = attributes.getFirst();
        String text = Mappings.literal(argument, classes).orElse(null);
        return text != null && text.isEmpty() ? null : Value.source(text, argument);
    }

    private void missing(Value site) {
        if (!missingReported) {
            missingReported = true;
            problems.add(new Problem(Kind.RESOLVER, site, "В доступной конфигурации не найден источник версии."
                    + " Проверьте конфигурацию MVC или WebFlux и внешние настройки приложения"));
        }
    }

    private void format(Value value, boolean mapping) {
        if (value.known() && ApiVersions.semantic(value.text(), mapping).isEmpty()) {
            problems.add(new Problem(Kind.FORMAT, value, "Стандартный SemanticApiVersionParser ожидает от одного до"
                    + " трёх числовых компонентов. Знак + для нижней границы допустим только в аннотации маршрута"));
        }
    }

    private void checkPath(MethodDeclaration method, AnnotationExpr mapping, Value version) {
        Integer position = index(settings.pathSegment()).filter(value -> value >= 0).orElse(null);
        if (position == null) {
            return;
        }
        for (RoutePath path : MappedRoutes.paths(method, mapping, classes)) {
            if (!path.problem().isEmpty() || Mappings.dynamic(path.path()) || path.path().contains("**")
                    || path.variables().stream().anyMatch(RoutePath.Variable::tail)) {
                continue;
            }
            List<String> segments = Arrays.stream(path.path().split("/")).filter(item -> !item.isEmpty()).toList();
            String reason = failure(segments, position, version.text());
            if (!reason.isEmpty()) {
                problems.add(new Problem(Kind.SEGMENT, Value.source(version.text(), mapping),
                        "Для пути '" + path.path() + "' выбран сегмент " + position + ". " + reason
                                + ". Нумерация сегментов начинается с 0"));
                return;
            }
        }
    }

    private String failure(List<String> segments, int position, String mapping) {
        if (position >= segments.size()) {
            return "В пути нет сегмента с таким индексом";
        }
        String fixed = segments.get(position);
        if (fixed.contains("{") || fixed.contains("*") || fixed.contains("?") || fixed.contains("%")) {
            return "";
        }
        return accepts(mapping, fixed) ? "" : "Значение сегмента несовместимо с версией " + mapping;
    }

    private static Optional<Integer> index(Value option) {
        if (option == null || !option.known()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(option.text()));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private static boolean accepts(String mapping, String candidate) {
        Optional<String> minimum = ApiVersions.semantic(mapping, true);
        Optional<String> version = ApiVersions.semantic(candidate, false);
        if (minimum.isEmpty() || version.isEmpty()) {
            return false;
        }
        if (!minimum.get().endsWith("+")) {
            return version.get().equals(minimum.get());
        }
        String[] parts = minimum.get().substring(0, minimum.get().length() - 1).split("\\.");
        String[] requested = version.get().split("\\.");
        for (int i = 0; i < parts.length; i++) {
            int expected = Integer.parseInt(parts[i]);
            int actual = Integer.parseInt(requested[i]);
            if (expected != actual) {
                return actual > expected;
            }
        }
        return true;
    }
}
