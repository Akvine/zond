package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.OutboundRequests;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class UnboundedRequestCollectionRule extends AbstractRule implements ProjectRule {
    private static final Set<String> COLLECTION_TYPES = Set.of("List", "Set", "Collection", "Map", "ArrayList");

    // byte[] и char[] приходят одной строкой, а не набором элементов: их размер ограничен размером запроса
    private static final Set<String> SCALAR_ARRAYS = Set.of("byte[]", "char[]");

    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");
    // Параметр обработчика, в который Spring разбирает тело или поля запроса
    private static final Set<String> BINDING_ANNOTATIONS = Set.of("RequestBody", "ModelAttribute", "RequestPart");
    // Сообщение из очереди тоже приходит извне
    private static final Set<String> LISTENER_ANNOTATIONS =
            Set.of("KafkaListener", "RabbitListener", "JmsListener", "SqsListener", "StreamListener");

    // Запасной признак, когда в проверку не попал ни один контроллер: имя класса либо аннотации валидации
    private static final Pattern REQUEST_NAME = Pattern.compile(".*(Request|Form|Command|Payload)$");
    private static final Set<String> PERSISTENT =
            Set.of("Entity", "JmixEntity", "Embeddable", "MappedSuperclass", "Document", "Table");
    private static final Set<String> VALIDATION_ANNOTATIONS = Set.of(
            "NotNull", "NotBlank", "NotEmpty", "Valid", "Min", "Max", "Pattern", "Positive", "PositiveOrZero",
            "Email", "Size");
    // Настройки приложения проверяются теми же аннотациями (@NotEmpty, @Valid), но читаются из своего файла,
    // а не приходят от клиента: KafkaProperties.bootstrapServers, RetrySettings.codes
    private static final Set<String> SETTINGS_ANNOTATIONS = Set.of("ConfigurationProperties", "Configuration");
    private static final Pattern SETTINGS_NAME = Pattern.compile(".*(Properties|Config|Configuration|Settings|Options)$");
    // Свой формат передачи: GetAliasesRequest(StreamInput in) и writeTo(StreamOutput out) в Elasticsearch,
    // Externalizable, Hadoop Writable. Объект собирает из байтов сам код, Bean Validation до него не доходит
    private static final Pattern WIRE_INPUT = Pattern.compile(".*Input$|^(InputStream|ByteBuffer)$");
    private static final Set<String> WIRE_METHODS = Set.of("writeTo", "writeExternal", "readExternal", "readFields");

    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_REQUEST_COLLECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет коллекции во входных DTO без верхней границы числа элементов";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        // Какие классы принимают данные извне, видно по обработчикам запросов и сообщений. Имя класса об этом
        // не говорит: OrderRequest бывает и запросом, который приложение само отправляет другому сервису
        boolean handlersKnown = classes.all().stream().anyMatch(this::isHandler);
        Set<ClassOrInterfaceDeclaration> inbound = handlersKnown ? inboundTypes(classes, true, true) : Set.of();
        // Запрос присылает кто угодно, а сообщение в очередь обычно кладет свой же сервис: уверенности меньше
        Set<ClassOrInterfaceDeclaration> fromRequests = handlersKnown ? inboundTypes(classes, true, false) : Set.of();

        Set<ClassOrInterfaceDeclaration> outbound =
                handlersKnown ? Set.of() : OutboundRequests.find(sourceFiles, classes);
        Set<VariableDeclarator> checked = inbound.isEmpty() ? Set.of()
                : RequestCollectionLimits.checks(sourceFiles, classes, this::acceptsInput);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                boolean accepts = handlersKnown ? inbound.contains(type)
                        : looksLikeRequest(type) && !outbound.contains(type);
                if (type.isInterface() || !accepts) {
                    continue;
                }
                for (FieldDeclaration field : type.getFields()) {
                    if (field.isStatic()) {
                        continue;
                    }
                    for (VariableDeclarator member : field.getVariables()) {
                        if (isCollection(member) && !RequestCollectionLimits.annotated(type, field, member)) {
                            violations.add(report(sourceFile, field, member, type,
                                    fromRequests.contains(type), checked.contains(member)));
                        }
                    }
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    private boolean isHandler(ClassOrInterfaceDeclaration type) {
        return !TestClasses.isInside(type) && (Annotations.hasAny(type, CONTROLLERS)
                || type.getMethods().stream().anyMatch(method -> Annotations.hasAny(method, LISTENER_ANNOTATIONS)));
    }

    private boolean acceptsInput(MethodDeclaration method) {
        if (Annotations.hasAny(method, LISTENER_ANNOTATIONS)) {
            return !TestClasses.isInside(method);
        }
        return method.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> Annotations.hasAny(type, CONTROLLERS)).isPresent()
                && (method.getParameters().stream().anyMatch(parameter -> Annotations.hasAny(parameter, BINDING_ANNOTATIONS))
                || method.isPublic() && Annotations.has(method, "Override"));
    }

    // Классы, в которые разбирается запрос или сообщение, вместе с классами их полей и предками
    private Set<ClassOrInterfaceDeclaration> inboundTypes(ProjectClasses classes, boolean requests, boolean messages) {
        Deque<ClassOrInterfaceDeclaration> queue = new ArrayDeque<>();
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            if (TestClasses.isInside(type)) {
                continue;
            }
            if (requests && Annotations.hasAny(type, CONTROLLERS)) {
                // Аннотации параметров могут стоять и в интерфейсе, который контроллер реализует
                List<ClassOrInterfaceDeclaration> declarations = new ArrayList<>(List.of(type));
                type.getImplementedTypes().forEach(implemented -> classes.resolve(implemented)
                        .filter(ClassOrInterfaceDeclaration::isInterface)
                        .ifPresent(declarations::add));
                declarations.stream()
                        .flatMap(declaration -> declaration.getMethods().stream())
                        .flatMap(method -> method.getParameters().stream())
                        .filter(parameter -> Annotations.hasAny(parameter, BINDING_ANNOTATIONS))
                        .forEach(parameter -> collect(parameter.getType(), classes, queue));
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (messages && Annotations.hasAny(method, LISTENER_ANNOTATIONS)) {
                    for (Parameter parameter : method.getParameters()) {
                        collect(parameter.getType(), classes, queue);
                    }
                }
            }
        }

        Set<ClassOrInterfaceDeclaration> inbound = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            ClassOrInterfaceDeclaration type = queue.poll();
            if (!inbound.add(type)) {
                continue;
            }
            classes.parent(type).ifPresent(queue::add);
            type.getFields().stream()
                    .filter(field -> !field.isStatic())
                    .forEach(field -> collect(field.getElementType(), classes, queue));
        }
        return inbound;
    }

    // Сам тип и все, что стоит в его угловых скобках: List<OrderLine> -> OrderLine
    private void collect(Type type, ProjectClasses classes, Deque<ClassOrInterfaceDeclaration> queue) {
        if (type.isArrayType()) {
            collect(type.asArrayType().getComponentType(), classes, queue);
            return;
        }
        if (!type.isClassOrInterfaceType()) {
            return;
        }
        // Тип ищется с учетом импортов: OrderRequest бывает и свой, и из клиента другого сервиса,
        // а Update из библиотеки - не одноименный класс проекта
        classes.resolve(type.asClassOrInterfaceType())
                .filter(found -> !found.isInterface())
                .ifPresent(queue::add);
        type.asClassOrInterfaceType().getTypeArguments()
                .ifPresent(arguments -> arguments.forEach(argument -> collect(argument, classes, queue)));
    }

    private boolean hasOwnWireFormat(ClassOrInterfaceDeclaration type) {
        boolean readsItself = type.getConstructors().stream()
                .anyMatch(constructor -> constructor.getParameters().size() == 1
                        && WIRE_INPUT.matcher(LocalTypes.typeName(constructor.getParameter(0).getType())).matches());
        return readsItself || type.getMethods().stream().anyMatch(method -> WIRE_METHODS.contains(method.getNameAsString()));
    }

    private boolean looksLikeRequest(ClassOrInterfaceDeclaration type) {
        // @Email и @NotNull на полях сущности - проверка перед сохранением, а не признак запроса
        if (Annotations.hasAny(type, PERSISTENT)) {
            return false;
        }
        if (hasOwnWireFormat(type) || isSettings(type)) {
            return false;
        }
        return REQUEST_NAME.matcher(type.getNameAsString()).matches()
                || type.getFields().stream().anyMatch(field -> Annotations.hasAny(field, VALIDATION_ANNOTATIONS));
    }

    // Сам класс настроек либо вложенный в него: KafkaProperties.Ssl
    private boolean isSettings(ClassOrInterfaceDeclaration type) {
        Optional<ClassOrInterfaceDeclaration> current = Optional.of(type);
        while (current.isPresent()) {
            if (Annotations.hasAny(current.get(), SETTINGS_ANNOTATIONS)
                    || SETTINGS_NAME.matcher(current.get().getNameAsString()).matches()) {
                return true;
            }
            current = current.get().findAncestor(ClassOrInterfaceDeclaration.class);
        }
        return false;
    }

    private boolean isCollection(VariableDeclarator member) {
        Type type = member.getType();
        return COLLECTION_TYPES.contains(LocalTypes.typeName(type))
                || type.isArrayType() && !SCALAR_ARRAYS.contains(type.asString());
    }

    private Violation report(SourceFile file, FieldDeclaration field, VariableDeclarator member,
                             ClassOrInterfaceDeclaration type, boolean request, boolean checked) {
        Node location = field.getVariables().size() == 1 ? field : member;
        String subject = "Коллекция '" + member.getNameAsString() + "' в DTO '" + type.getNameAsString() + "'. ";
        if (checked) {
            return violation(file, location, subject + "В коде есть проверка размера после чтения запроса."
                    + " Убедитесь, что она действует на всех путях и лимит задан также при чтении.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, location, subject + "Не найдена верхняя граница числа элементов."
                + " Проверьте лимит входных данных и задайте @Size(max = ...).")
                .withConfidence(request ? Confidence.PROBABLE : Confidence.SUSPICION);
    }
}
