package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.Node;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.*;
import ru.akvine.zond.rules.Rule;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/** Общие индексы синтаксического дерева. Индекс не удерживает сам список исходников PerSources. */
public final class Review {
    private static final PerSources<Index> INDEX = new PerSources<>();
    private final ScanContext context;
    private final Rule rule;
    private final Set<Violation> results = new LinkedHashSet<>();
    private Index index;
    private final boolean explainPaths;

    private static final class Index {
        final ErrorPath steps;
        final List<MethodDeclaration> methods = new ArrayList<>();
        final Set<String> publishers = new HashSet<>();
        final Map<String, List<MethodCallExpr>> calls = new HashMap<>();

        public Index(List<SourceFile> files) {
            steps = new ErrorPath(files);
            for (SourceFile file : files) {
                for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
                    methods.add(method);
                    if (ReactiveFacts.returnsPublisher(method)) {
                        publishers.add(method.getNameAsString());
                    }
                }
                for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                    calls.computeIfAbsent(call.getNameAsString(), ignored -> new ArrayList<>()).add(call);
                }
            }
        }
    }

    public Review(ScanContext context, Rule rule) {
        this(context, rule, false);
    }

    public Review(ScanContext context, Rule rule, boolean explainPaths) {
        this.context = context;
        this.rule = rule;
        this.explainPaths = explainPaths;
    }

    public boolean explainPaths() { return explainPaths; }
    public Violation.Step step(Node node, String action, int task) {
        return index().steps.step(node, action, task);
    }

    /** Сохраняет точный диапазон для сопоставления нескольких диагностик одного выражения. */
    public void reportAt(Node node, String detail) {
        index().steps.file(node).ifPresent(path ->
                results.add(new Violation(rule.errorLevel(), rule.errorType(), rule.code(), rule.name(), path,
                        node.getBegin().map(p -> p.line).orElse(1), rule.description() + ". " + detail,
                        rule.confidence(), List.of(), FindingEvidence.at(node, FindingEvidence.Kind.RULE, List.of()))));
    }

    public void report(Node node, String detail, List<Violation.Step> steps) {
        index().steps.file(node).ifPresent(path ->
                results.add(new Violation(rule.errorLevel(), rule.errorType(), rule.code(), rule.name(), path,
                        node.getBegin().map(p -> p.line).orElse(1), rule.description() + ". " + detail,
                        rule.confidence(), steps)));
    }

    private Index index() {
        if (index == null) {
            index = INDEX.get(context.sources(), Index::new);
        }
        return index;
    }

    public ScanContext context() { return context; }
    public ProjectClasses classes() { return ProjectClasses.of(context.sources()); }
    public CallGraph graph() { return CallGraph.of(context.sources()); }
    public Stream<MethodDeclaration> methods() { return index().methods.stream(); }
    public Stream<MethodCallExpr> calls(String... names) {
        Index data = index();
        return Arrays.stream(names).flatMap(name -> data.calls.getOrDefault(name, List.of()).stream());
    }

    public boolean mayReturnPublisher(MethodCallExpr call) {
        return index().publishers.contains(call.getNameAsString());
    }

    public Stream<TextFile> files(TextFileType type) {
        return context.textFiles().stream().filter(file -> file.type() == type);
    }

    public void report(Node node, String detail) {
        report(node, detail, List.of());
    }

    public void report(Path path, int line, String detail) {
        results.add(new Violation(rule.errorLevel(), rule.errorType(), rule.code(), rule.name(), path, line,
                rule.description() + ". " + detail, rule.confidence()));
    }

    public List<Violation> results() { return List.copyOf(results); }

    /** Не объединяем значения из разных профилей или из неоднозначных YAML-документов. */
    public Optional<String> setting(String key) {
        SpringConditions conditions = SpringConditions.of(context);
        if (conditions.explicitProfiles()) {
            return conditions.rawSetting(key);
        }
        List<String> values = context.configFiles().stream()
                .filter(file -> file.properties().stream().noneMatch(p -> p.key().equals("spring.config.activate.on-profile")))
                .flatMap(file -> file.productionProperties().stream())
                .filter(p -> normalized(p.key()).equals(normalized(key))).map(ConfigProperty::value)
                .distinct().limit(2).toList();
        return values.size() == 1 ? Optional.ofNullable(values.getFirst()) : Optional.empty();
    }

    private static String normalized(String key) {
        return key.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
    }
}
