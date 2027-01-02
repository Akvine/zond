package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MapperFactories;

import java.util.ArrayList;
import java.util.List;

@Component
public class MapperPerCallRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public MapperPerCallRule() {
        this(0);
    }

    @Autowired
    public MapperPerCallRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.MAPPER_PER_CALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное создание JSON-мапперов, контекстов JAXB и XML-фабрик при обработке данных";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        List<Violation> findings = new ArrayList<>();
        MapperLifetime lifetime = new MapperLifetime(files, targetJava);
        DataSteps steps = new DataSteps(files);
        for (SourceFile source : files) {
            for (ObjectCreationExpr site : source.nodesOf(ObjectCreationExpr.class)) {
                check(source, site, lifetime, steps, findings);
            }
            for (MethodCallExpr site : source.nodesOf(MethodCallExpr.class)) {
                check(source, site, lifetime, steps, findings);
            }
            for (MethodReferenceExpr site : source.nodesOf(MethodReferenceExpr.class)) {
                check(source, site, lifetime, steps, findings);
            }
        }
        return findings;
    }

    public void check(SourceFile source, Expression site, MapperLifetime lifetime, DataSteps steps, List<Violation> findings) {
        String type = MapperFactories.created(site);
        if (type == null) {
            return;
        }
        MapperLifetime.Use use = lifetime.usage(site);
        if (use == null) {
            return;
        }
        String place = switch (use.frequency()) {
            case ELEMENT -> use.exact() ? "При обходе данных повторно создаётся "
                    : "При обходе данных возможны повторные вызовы фабрики для ";
            case SCOPED -> "При создании каждого экземпляра бина заново инициализируется ";
            case TASK -> "При запуске задачи заново инициализируется ";
            case METHOD -> "При каждом выполнении этого участка метода создаётся ";
        };
        Node location = DataSteps.location(site);
        boolean unused = type.equals("Gson") && site instanceof MethodCallExpr call
                && call.getNameAsString().equals("create") && site.getParentNode().orElse(null) instanceof ExpressionStmt;
        String advice = unused ? "Результат create() отбрасывается. Если проверка настроек здесь не требуется,"
                + " уберите завершающий create(), сохранив вызовы настройки GsonBuilder." : advice(type);
        Violation finding = violation(source, location, place + type + ". " + advice);
        if (!use.exact() || type.equals("JAXBContext") && site instanceof MethodCallExpr call
                && call.getArguments().stream().anyMatch(arg -> !arg.isClassExpr() && !arg.isStringLiteralExpr())) {
            finding = finding.withConfidence(Confidence.SUSPICION);
        }
        if (explainPaths()) {
            Node origin = use.origin();
            if (origin == site) {
                origin = Loops.enclosingIteration(site).orElse(site);
            }
            if (origin != site) {
                steps.add(origin, place + type);
            }
            steps.add(location, "Создание " + type);
            finding = steps.finish(finding);
        }
        findings.add(finding);
    }

    public static String advice(String type) {
        // Yaml из SnakeYAML сюда не входит. Один общий экземпляр у нескольких потоков небезопасен.
        return switch (type) {
            case "Gson" -> "При одинаковых настройках используйте заранее настроенный экземпляр."
                    + " Убедитесь, что адаптеры потокобезопасны и не хранят состояние конкретного запроса.";
            case "ObjectMapper", "JsonMapper", "XmlMapper" ->
                    "При одинаковых настройках используйте заранее настроенный экземпляр."
                            + " Не меняйте общие настройки во время работы.";
            case "JAXBContext" -> "Для одного набора классов и загрузчика можно переиспользовать контекст JAXB."
                    + " Ограничьте размер и время жизни кеша. Создавайте Marshaller и Unmarshaller отдельно для каждой операции.";
            default -> "Проверьте стоимость инициализации при профилировании. Сохраните параметры обработки XML"
                    + " и изолируйте непотокобезопасные объекты.";
        };
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
