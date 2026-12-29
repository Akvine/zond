package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import java.beans.Introspector;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import ru.akvine.zond.models.SourceFile;

/** Точки входа, которые контейнер вызывает сам, в том числе через собственную аннотацию проекта. */
public final class ApplicationEntrypoints {
    private static final PerSources<ApplicationEntrypoints> CACHE = new PerSources<>();
    private static final DataKey<Boolean> REGISTERED = new DataKey<>() {};
    private static final Set<String> CALLBACKS = Set.of(
            "Scheduled", "Schedules", "Schedule", "Timeout", "Recover",
            "PostConstruct", "PreDestroy", "Bean", "EventListener", "TransactionalEventListener",
            "KafkaListener", "KafkaListeners", "KafkaHandler", "JmsListener", "JmsListeners",
            "RabbitListener", "RabbitListeners", "RabbitHandler", "SqsListener", "StreamListener",
            "MessageMapping", "SubscribeMapping", "ServiceActivator", "InboundChannelAdapter",
            "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "PatchMapping", "DeleteMapping",
            "ExceptionHandler", "InitBinder", "ModelAttribute", "OnMessage", "OnOpen", "OnClose",
            "PrePersist", "PostPersist", "PreUpdate", "PostUpdate", "PreRemove", "PostRemove", "PostLoad",
            "BeforeStep", "AfterStep", "BeforeJob", "AfterJob", "XxlJob", "JobHandler", "Command");
    private static final Set<String> STEREOTYPES = Set.of("Component", "Service", "Repository", "Named", "Controller");
    private final ExternalCallbacks callbacks = new ExternalCallbacks();
    private final Map<String, Set<String>> classes = new HashMap<>();
    private final Map<String, Set<String>> targets = new HashMap<>();
    private final Map<String, Set<String>> jobs = new HashMap<>();

    public static void install(List<SourceFile> sources) {
        CACHE.get(sources, ApplicationEntrypoints::new);
    }

    public static boolean registered(MethodDeclaration method) {
        return method.containsData(REGISTERED) || Annotations.hasAny(method, CALLBACKS);
    }

    public ApplicationEntrypoints(List<SourceFile> sources) {
        Set<String> callbacks = new HashSet<>(CALLBACKS);
        Set<Path> resources = new HashSet<>();
        List<AnnotationDeclaration> annotations = new ArrayList<>();
        for (SourceFile source : sources) {
            this.callbacks.index(source);
            ReflectiveCalls.of(source).markExternal(source);
            annotations.addAll(source.nodesOf(AnnotationDeclaration.class));
            for (Path dir = source.path().getParent(); dir != null; dir = dir.getParent()) {
                if (dir.endsWith("src")) {
                    resources.add(dir.resolve("main/resources"));
                    break;
                }
            }
        }
        // Неподвижная точка охватывает несколько уровней составных аннотаций и заканчивается даже при цикле.
        boolean changed;
        do {
            changed = false;
            for (AnnotationDeclaration annotation : annotations) {
                if (Annotations.hasAny(annotation, callbacks)) {
                    changed |= callbacks.add(annotation.getNameAsString());
                }
            }
        } while (changed);
        for (Path directory : resources) {
            readResources(directory);
        }
        for (Map.Entry<String, Set<String>> entry : jobs.entrySet()) {
            for (String owner : classes.getOrDefault(entry.getKey(), Set.of())) {
                targets.computeIfAbsent(owner, key -> new HashSet<>()).addAll(entry.getValue());
            }
        }
        for (SourceFile source : sources) {
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                Set<String> configured = configured(type);
                for (MethodDeclaration method : type.getMethods()) {
                    if (configured.contains(method.getNameAsString()) || Annotations.hasAny(method, callbacks)
                            || this.callbacks.registered(type, method)) {
                        method.setData(REGISTERED, true);
                    }
                }
            }
        }
    }

    public Set<String> configured(TypeDeclaration<?> owner) {
        if (targets.isEmpty() && jobs.isEmpty()) {
            return Set.of();
        }
        Set<String> methods = new HashSet<>(targets.getOrDefault(owner.getFullyQualifiedName().orElse(""), Set.of()));
        for (AnnotationExpr annotation : owner.getAnnotations()) {
            if (STEREOTYPES.contains(annotation.getName().getIdentifier())) {
                String name = Evidence.member(annotation, "value");
                String bean = name.isBlank() ? Introspector.decapitalize(owner.getNameAsString()) : name;
                methods.addAll(jobs.getOrDefault(bean, Set.of()));
            }
        }
        return methods;
    }

    public void readResources(Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            files.filter(path -> path.toString().endsWith(".xml") || path.endsWith("reflect-config.json")
                    || path.endsWith("reachability-metadata.json"))
                    .filter(Files::isRegularFile).limit(20_000).forEach(path -> {
                        if (path.toString().endsWith(".xml")) {
                            readXml(factory, path);
                        } else {
                            callbacks.read(path);
                        }
                    });
        } catch (IOException | UncheckedIOException ignored) {
            // Отсутствие каталога ресурсов не отменяет анализ аннотаций.
        }
    }

    public void readXml(XMLInputFactory factory, Path file) {
        try {
            if (Files.size(file) > 1_000_000) {
                return;
            }
            try (InputStream input = Files.newInputStream(file)) {
                XMLStreamReader reader = factory.createXMLStreamReader(input);
                try {
                    while (reader.hasNext()) {
                        if (reader.next() == XMLStreamConstants.START_ELEMENT) {
                            registerElement(reader);
                        }
                    }
                } finally {
                    reader.close();
                }
            }
        } catch (XMLStreamException | IOException ignored) {
            // Файл может быть шаблоном, а не готовым XML.
        }
    }

    public void registerElement(XMLStreamReader element) {
        String tag = element.getLocalName();
        if (tag.equals("bean")) {
            String type = attribute(element, "class");
            if (type.isBlank()) {
                return;
            }
            for (String name : (attribute(element, "id") + " " + attribute(element, "name")).split("[,;\\s]+")) {
                if (!name.isBlank()) {
                    classes.computeIfAbsent(name, key -> new HashSet<>()).add(type);
                }
            }
            add(targets, type, attribute(element, "init-method"));
            add(targets, type, attribute(element, "destroy-method"));
            add(targets, type, attribute(element, "factory-method"));
        } else if (tag.equals("scheduled") || tag.equals("listener") || tag.equals("service-activator")) {
            add(jobs, attribute(element, "ref"), attribute(element, "method"));
        }
    }

    public static String attribute(XMLStreamReader element, String name) {
        String value = element.getAttributeValue(null, name);
        return value == null ? "" : value.strip();
    }

    public static void add(Map<String, Set<String>> index, String key, String method) {
        if (!key.isBlank() && !method.isBlank()) {
            index.computeIfAbsent(key, name -> new HashSet<>()).add(method);
        }
    }
}
