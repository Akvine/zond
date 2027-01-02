package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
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
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.OutboundRequests;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.routes.RequestModels;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValidationGroups;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class UnboundedRequestCollectionRule extends AbstractRule implements ProjectRule {
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "List", "Set", "Collection", "Map", "ArrayList", "LinkedList", "SortedSet", "NavigableSet",
            "SortedMap", "NavigableMap", "Queue", "Deque", "ArrayDeque", "PriorityQueue", "HashSet", "TreeSet",
            "LinkedHashSet", "TreeMap", "HashMap", "LinkedHashMap", "EnumMap", "EnumSet", "Vector");
    private static final Set<String> CONCURRENT = Set.of(
            "ConcurrentMap", "ConcurrentHashMap", "CopyOnWriteArrayList", "CopyOnWriteArraySet", "ConcurrentLinkedQueue");

    // byte[] и char[] приходят одной строкой, а не набором элементов: их размер ограничен размером запроса
    private static final Set<String> SCALAR_ARRAYS = Set.of("byte[]", "char[]");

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
        RequestModels inputs = RequestModels.of(sourceFiles);
        Set<TypeDeclaration<?>> outbound =
                inputs.handlersKnown() ? Set.of() : OutboundRequests.find(sourceFiles, classes);
        Set<VariableDeclarator> checked = inputs.empty() ? Set.of()
                : RequestCollectionLimits.checks(sourceFiles, classes, RequestModels::accepts);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile file : sourceFiles) {
            // Имя тестовой заглушки не доказывает, что это объект входящего запроса.
            // Явная связь с обработчиком сохраняет приоритет над расположением исходника.
            if (!inputs.handlersKnown() && ExecutionSources.test(file)) {
                continue;
            }
            for (ClassOrInterfaceDeclaration type : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (type.isInterface() || inputs.handlersKnown() && inputs.routes(type).isEmpty()
                        || !inputs.handlersKnown() && (!looksLikeRequest(type) || outbound.contains(type))) {
                    continue;
                }
                for (FieldDeclaration field : type.getFields()) {
                    if (field.isStatic()) {
                        continue;
                    }
                    for (VariableDeclarator member : field.getVariables()) {
                        Node location = field.getVariables().size() == 1 ? field : member;
                        inspect(violations, file, type, field, location, member.getNameAsString(), member.getType(),
                                inputs.routes(type), checked.contains(member));
                    }
                }
            }
            for (RecordDeclaration record : file.nodesOf(RecordDeclaration.class)) {
                if (inputs.handlersKnown() ? inputs.routes(record).isEmpty()
                        : !looksLikeRequest(record) || outbound.contains(record)) {
                    continue;
                }
                for (Parameter component : record.getParameters()) {
                    inspect(violations, file, record, component, component, component.getNameAsString(),
                            component.getType(), inputs.routes(record), false);
                }
            }
        }
        return violations;
    }

    public void inspect(List<Violation> violations, SourceFile file, TypeDeclaration<?> owner,
                        NodeWithAnnotations<?> member, Node location, String name, Type type,
                        Set<RequestModels.Route> routes, boolean checked) {
        if (!isCollection(type)) {
            return;
        }
        boolean missing = routes.isEmpty()
                && !RequestSizeConstraints.bounded(owner, member, name, type, ValidationGroups.defaults());
        boolean request = false;
        for (RequestModels.Route route : routes) {
            if (route.accepts(owner, member, name)
                    && !RequestSizeConstraints.bounded(owner, member, name, type, route.groups())) {
                missing = true;
                request |= route.request();
            }
        }
        if (missing) {
            violations.add(report(file, location, name, owner, request, checked));
        }
    }

    public boolean looksLikeRequest(RecordDeclaration record) {
        return !TestClasses.isInside(record) && !Annotations.hasAny(record, PERSISTENT)
                && !Annotations.hasAny(record, SETTINGS_ANNOTATIONS)
                && !SETTINGS_NAME.matcher(record.getNameAsString()).matches()
                && (REQUEST_NAME.matcher(record.getNameAsString()).matches()
                || record.getParameters().stream().anyMatch(component -> Annotations.hasAny(component, VALIDATION_ANNOTATIONS)));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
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

    public boolean isCollection(Type type) {
        if (type.isArrayType()) {
            return !SCALAR_ARRAYS.contains(type.asString());
        }
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String name = type.asClassOrInterfaceType().getNameAsString();
        return COLLECTION_TYPES.contains(name) && LibraryTypes.compatible(type, "java.util." + name)
                || CONCURRENT.contains(name) && LibraryTypes.compatible(type, "java.util.concurrent." + name);
    }

    public Violation report(SourceFile file, Node location, String name, TypeDeclaration<?> type,
                            boolean request, boolean checked) {
        String subject = "Коллекция '" + name + "' в DTO '" + type.getNameAsString() + "'. ";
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
