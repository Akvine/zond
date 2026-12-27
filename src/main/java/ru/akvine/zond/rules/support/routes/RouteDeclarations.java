package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class RouteDeclarations {
    private static final Set<String> NAMED_ARGUMENTS = Set.of("PathVariable", "RequestHeader", "RequestParam",
            "CookieValue", "MatrixVariable", "RequestPart", "RequestAttribute", "SessionAttribute");

    private RouteDeclarations() {
    }

    public static void patterns(Review scan) {
        if (legacyMatcher(scan)) {
            return;
        }
        ProjectClasses classes = scan.classes();
        scan.methods().forEach(method -> Mappings.find(method).ifPresent(mapping ->
                MappedRoutes.paths(method, mapping, classes).stream()
                        .filter(path -> !path.problem().isEmpty() && !Mappings.dynamic(path.path()))
                        .findFirst().ifPresent(path -> scan.report(mapping, path.problem() + " в адресе '"
                                + path.path() + "'. Проверьте объединённый путь класса и метода"))));
    }

    private static boolean legacyMatcher(Review scan) {
        return scan.setting("spring.mvc.pathmatch.matching-strategy")
                .map(value -> value.replace("-", "").replace("_", "").equalsIgnoreCase("antpathmatcher"))
                .orElse(false) || scan.calls("setPatternParser").anyMatch(call ->
                call.getArguments().size() == 1 && call.getArgument(0).isNullLiteralExpr());
    }

    public static void aliases(Review scan) {
        ProjectClasses classes = scan.classes();
        for (SourceFile file : scan.context().sources()) {
            for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
                if (!annotation.isNormalAnnotationExpr() || !Mappings.hasMember(annotation, Set.of("value"))) {
                    continue;
                }
                boolean route = Mappings.isMapping(annotation);
                if (!route && (!NAMED_ARGUMENTS.contains(annotation.getName().getIdentifier())
                        || !RouteParameter.spring(annotation))) {
                    continue;
                }
                String alias = route ? "path" : "name";
                if (!Mappings.hasMember(annotation, Set.of(alias))) {
                    continue;
                }
                List<String> value = declared(annotation, "value", classes);
                List<String> other = declared(annotation, alias, classes);
                if (!value.isEmpty() && !other.isEmpty() && !value.equals(other)
                        && (route || !value.equals(List.of("")) && !other.equals(List.of("")))) {
                    scan.report(annotation, "В @" + annotation.getName().getIdentifier() + " атрибуты value и "
                            + alias + " задают одно значение. Оставьте один из них");
                }
            }
        }
    }

    private static List<String> declared(AnnotationExpr annotation, String name, ProjectClasses classes) {
        List<String> values = new ArrayList<>();
        for (Expression expression : AnnotationValues.expressions(annotation, Set.of(name))) {
            Optional<String> value = Mappings.literal(expression, classes);
            if (value.isEmpty()) {
                return List.of();
            }
            values.add(value.get());
        }
        return values;
    }

    public static void multiple(Review scan) {
        scan.methods().filter(method -> method.getAnnotations().size() > 1)
                .forEach(method -> multiple(scan, method));
    }

    private static void multiple(Review scan, MethodDeclaration method) {
        List<AnnotationExpr> mappings = method.getAnnotations().stream()
                .filter(Mappings::declaresRoute).limit(2).toList();
        if (mappings.size() == 2) {
            scan.report(mappings.get(1), "Метод '" + method.getNameAsString()
                    + "' использует @" + mappings.getFirst().getName().getIdentifier() + " и @"
                    + mappings.get(1).getName().getIdentifier() + ". Spring учитывает только одно отображение."
                    + " Укажите массив HTTP-методов в @RequestMapping или разделите обработчики");
        }
    }
}
