package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class MapperPerCallRule extends AbstractRule implements ProjectRule {
    // Yaml из SnakeYAML сюда не входит: он не потокобезопасен, и общий экземпляр в поле бина - уже ошибка
    private static final Set<String> HEAVY_TYPES = Set.of("ObjectMapper", "JsonMapper", "XmlMapper", "Gson");
    // Повторная инициализация контекста привязки и XML-фабрик может быть дорогой.
    private static final Set<String> JAXB_CONTEXT = Set.of("JAXBContext");
    private static final Set<String> XML_FACTORIES = Set.of(
            "DocumentBuilderFactory", "TransformerFactory", "XPathFactory", "SAXParserFactory", "XMLInputFactory",
            "XMLOutputFactory", "SchemaFactory");
    private static final Set<String> FACTORY_METHODS = Set.of("newInstance", "newFactory", "newDefaultInstance", "newDefaultFactory");
    private static final String BEAN = "Bean";
    private static final Set<String> SCOPED = Set.of("Scope", "RequestScope", "SessionScope");
    private static final Set<String> INITIALIZERS = Set.of("PostConstruct", "PreDestroy");

    @Override
    public String code() {
        return RuleCodes.MAPPER_PER_CALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ObjectMapper, Gson, JAXBContext, фабрики XML и подобные объекты, которые"
                + " создаются при каждом вызове метода";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        List<Violation> all = new ArrayList<>();
        for (SourceFile source : files) {
            all.addAll(check(source, files));
        }
        return all;
    }

    private List<Violation> check(SourceFile sourceFile, List<SourceFile> files) {
        List<Violation> violations = new ArrayList<>(sourceFile.nodesOf(ObjectCreationExpr.class).stream()
                .filter(creation -> HEAVY_TYPES.contains(creation.getType().getNameAsString()))
                .filter(creation -> repeated(creation, files) && !TestClasses.isInside(creation))
                .map(creation -> violation(sourceFile, creation, "Метод повторно создаёт '" + creation
                        + "'. При частых вызовах и одинаковых настройках используйте заранее настроенный экземпляр."
                        + " Не меняйте общие настройки во время работы."))
                .toList());
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!FACTORY_METHODS.contains(call.getNameAsString()) || call.getScope().isEmpty()
                    || !repeated(call, files) || TestClasses.isInside(call)) {
                continue;
            }
            String owner = call.getScope().get().toString();
            if (JAXB_CONTEXT.contains(owner)) {
                violations.add(violation(sourceFile, call, "Вызов '" + call
                        + "' заново создаёт контекст JAXB. При частых вызовах переиспользуйте контекст для того же"
                        + " набора классов и загрузчика. Создавайте Marshaller и Unmarshaller отдельно для каждой операции."));
            } else if (XML_FACTORIES.contains(owner)) {
                violations.add(violation(sourceFile, call, "Метод заново создаёт '" + call
                        + "'. Если это заметно при профилировании, сократите повторную инициализацию."
                        + " Сохраните параметры обработки XML и изолируйте непотокобезопасные объекты."));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private boolean repeated(Node creation, List<SourceFile> files) {
        if (!(Nodes.enclosingCallable(creation).orElse(null) instanceof MethodDeclaration method)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        if (Nodes.enclosingLoop(creation).isPresent()
                || creation.findAncestor(LambdaExpr.class).filter(lambda -> Nodes.isInside(lambda, method)).isPresent()) {
            return true;
        }
        if (Annotations.has(method, BEAN) && !Annotations.hasAny(method, SCOPED)) {
            return false;
        }
        if (SpringBeans.isBean(owner) && Annotations.hasAny(method, INITIALIZERS) && !Annotations.hasAny(owner, SCOPED)
                && CallGraph.incoming(files).uniqueCallsTo(method).isEmpty()) {
            return false;
        }
        if (method.isStatic()) {
            String result = LocalTypes.typeName(method.getType());
            return !method.getParameters().isEmpty() && !HEAVY_TYPES.contains(result)
                    && !JAXB_CONTEXT.contains(result) && !XML_FACTORIES.contains(result);
        }
        return true;
    }
}
