package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Stream;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.Types;

/**
 * Анализ потока данных по всему проекту: значения переменных прослеживаются внутри метода и через вызовы.
 * Считается один раз на сканирование - правила разбирают готовые находки по видам.
 * <p>
 * Через вызов значение проходит по сводке метода: что он возвращает, к каким параметрам обращается без
 * проверки, бросает ли исключение всегда. Общая сводка не зависит от места вызова. Если аргументы
 * или состояние объекта уточняют результат, рядом хранится сводка для конкретного входа.
 */
public final class FlowAnalysis implements FlowInterpreter.Host {
    private static final String BOOLEAN_TYPE = "boolean";
    private static final Set<String> NULLABLE_ANNOTATIONS = Set.of("Nullable", "CheckForNull");
    private static final Set<String> NON_NULL_ANNOTATIONS = Set.of("NonNull", "Nonnull");

    // Проверять, что вернет метод для null, имеет смысл только у коротких методов-проверок
    private static final int MAX_CHECKED_PARAMETERS = 3;
    // Соглашение проекта видно, когда вызовов хотя бы столько, а проверяют на null меньше пятой части из них
    private static final int MIN_CALLS_FOR_CONVENTION = 5;
    private static final int CHECKED_SHARE_DIVISOR = 5;
    private static final Set<String> NULL_AWARE_WRAPPERS = Set.of(
            "ofNullable",
            "requireNonNull",
            "requireNonNullElse",
            "isNull",
            "nonNull",
            "defaultIfNull",
            "firstNonNull",
            "checkNotNull",
            "notNull");

    private record Request(SmtOptions options, FlowDemand demand) {}

    private static final PerSources<Map<Request, FlowAnalysis>> ANALYSES = new PerSources<>();
    private static final SourceIndexes.Key<Map<Request, List<Located>>> SCAN_FINDINGS = new SourceIndexes.Key<>();
    private final SmtSession smt;

    public enum Kind {
        NULL_DEREFERENCE,
        POSSIBLE_NULL_DEREFERENCE,
        NULL_ARGUMENT,
        CONSTANT_CONDITION,
        UNREACHABLE_CODE,
        DIVISION_BY_ZERO,
        NON_FINITE_ARITHMETIC,
        INDEX_OUT_OF_BOUNDS,
        EMPTY_OPTIONAL,
        USE_AFTER_CLOSE
    }

    /**
     * Находка анализа, еще не привязанная к правилу
     */
    public record Finding(Kind kind, Node node, String message, Confidence confidence, Finding cause, Node origin) {
        public Finding(Kind kind, Node node, String message, Confidence confidence, Finding cause) {
            this(kind, node, message, confidence, cause, null);
        }

        public Finding(Kind kind, Node node, String message, Confidence confidence) {
            this(kind, node, message, confidence, null);
        }

        /**
         * Находка, уверенность которой определяет правило
         */
        public Finding(Kind kind, Node node, String message) {
            this(kind, node, message, null);
        }
    }

    /**
     * Находка вместе с файлом, в котором она сделана
     */
    public record Located(SourceFile file, Finding finding) {}

    private final CallGraph callGraph;
    private final AllocationFlow allocations;
    private final IncrementalSummary persisted;
    private final ProjectClasses classes;
    private final Map<MethodDeclaration, FlowSummary> summaries = new IdentityHashMap<>();
    private final Set<MethodDeclaration> inProgress = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<MethodCallExpr, Optional<MethodDeclaration>> targets = new IdentityHashMap<>();
    private final Map<MethodCallExpr, FlowValue> annotations = new IdentityHashMap<>();

    // Ключом внешней карты служит само объявление: одинаково написанные методы в разных классах независимы.
    private static final int MAX_SPECIALIZATION_COST = 24;
    private static final int MAX_FORWARDING_DEPTH = 16;
    private final Map<MethodDeclaration, Integer> costs = new IdentityHashMap<>();
    private int activeCost;
    private static final int MAX_CONTEXTS_PER_METHOD = 24;
    private static final int MAX_CONTEXTS_PER_SCAN = 12_000;
    private final int contextLimit;
    private final Map<MethodDeclaration, Map<CallContext, Specialization>> contexts = new IdentityHashMap<>();
    private int sharedLeafContexts;
    private final Map<TypeDeclaration<?>, FlowFields> fieldLayouts = new IdentityHashMap<>();
    private final Set<MethodDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private int contextCount;
    // Если вложенное уточнение оборвалось, все активные вызовы зависят от места обрыва.
    private int interruptedSpecializations;

    public record Specialization(FlowSummary summary, List<Finding> errors) {}

    // Имя и число параметров -> сколько таких методов в проекте
    private final Map<String, Integer> signatures = new HashMap<>();
    private final List<Located> findings = new ArrayList<>();
    // Имена методов проекта, помеченных @Nullable либо @NonNull: только их вызовы стоит разрешать ради аннотации
    private final Set<String> annotatedMethods = new HashSet<>();
    private final Map<MethodCallExpr, Optional<FlowSummary>> resolved = new IdentityHashMap<>();
    // Метод -> результат почти нигде не проверяют на null
    private final Map<MethodDeclaration, Boolean> usuallyUnchecked = new IdentityHashMap<>();

    public static FlowAnalysis of(List<SourceFile> sources) {
        return of(sources, SmtOptions.DEFAULT);
    }

    public static FlowAnalysis of(List<SourceFile> sources, SmtOptions options) {
        return forRules(sources, options, Set.of());
    }

    public static FlowAnalysis forRules(List<SourceFile> sources, SmtOptions options, Set<Kind> requested) {
        Request request = new Request(options, FlowDemand.forRules(requested));
        return ANALYSES.get(sources, ignored -> new ConcurrentHashMap<>())
                .computeIfAbsent(request, key -> analyze(sources, key));
    }

    /**
     * Все правила сканера запрашивают один набор проверок модуля и читают только свои находки.
     * После завершения анализа оставляем в индексе только список находок, освобождая таблицы
     * вызовов, контексты интерпретатора и сводки до окончания остальных правил.
     */
    public static Stream<Located> findingsForRules(
            List<SourceFile> sources, SmtOptions options, Set<Kind> requested, Set<Kind> reported) {
        if (sources.isEmpty()) {
            return Stream.empty();
        }
        AnalysisRun run = AnalysisRun.of(sources.getFirst().unit()).orElse(null);
        if (run == null) {
            // При вызове правила отдельно сохраняем общий кеш с публичным API анализа.
            return select(forRules(sources, options, requested).findings, reported);
        }
        Map<Request, List<Located>> reports =
                run.indexes().get(SCAN_FINDINGS, sources, ignored -> new ConcurrentHashMap<>());
        Request request = new Request(options, FlowDemand.forRules(requested));
        List<Located> results = reports.computeIfAbsent(request, key -> analyze(sources, key).findings);
        return select(results, reported);
    }

    private static FlowAnalysis analyze(List<SourceFile> sources, Request request) {
        try (SmtSession session = new SmtSession(request.options())) {
            return new FlowAnalysis(sources, session, request.demand());
        }
    }

    public FlowAnalysis(List<SourceFile> sources, SmtSession session) {
        this(sources, session, FlowDemand.ALL);
    }

    private FlowAnalysis(List<SourceFile> sources, SmtSession session, FlowDemand demand) {
        this.smt = session;
        Optional<AnalysisRun> runInfo = sources.isEmpty()
                ? Optional.<AnalysisRun>empty()
                : AnalysisRun.of(sources.getFirst().unit());
        this.contextLimit = runInfo.map(AnalysisRun::contextLimit).orElse(MAX_CONTEXTS_PER_SCAN);
        this.persisted = runInfo.filter(run -> run.store.enabled())
                .map(run -> new IncrementalSummary(run.store, this::targetOf))
                .orElse(null);
        this.callGraph = CallGraph.of(sources);
        this.classes = ProjectClasses.of(sources);
        this.allocations = new AllocationFlow(callGraph, classes, this::constructorFields);
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                // Объявление без тела (метод интерфейса) другого поведения не дает: считаем только тела
                if (method.getBody().isPresent()) {
                    signatures.merge(signature(method), 1, Integer::sum);
                }
                if (annotatedReturn(method) != null) {
                    annotatedMethods.add(method.getNameAsString());
                }
            }
        }
        Set<MethodDeclaration> roots = demand.roots(sources, callGraph);
        for (SourceFile source : sources) {
            analyze(source, demand.kinds().isEmpty() ? null : roots);
        }
        removeRepeatedCalls();
        contexts.clear();
        fieldLayouts.clear();
    }

    @Override
    public FlowFields initialFields(TypeDeclaration<?> owner) {
        return fieldLayouts.computeIfAbsent(owner, FlowInterpreter.Host.super::initialFields);
    }

    // Самостоятельная ошибка внутри метода уже показана там. Переносим наружу только ошибки,
    // возникающие из-за конкретного вызова. Сравнение по ссылке не смешивает узлы из разных файлов.
    private void removeRepeatedCalls() {
        Map<Node, Set<Kind>> reported = new IdentityHashMap<>();
        for (Located located : findings) {
            Finding issue = located.finding();
            reported.computeIfAbsent(issue.node(), ignored -> EnumSet.noneOf(Kind.class))
                    .add(issue.kind());
        }
        findings.removeIf(located -> {
            for (Finding cause = located.finding().cause(); cause != null; cause = cause.cause()) {
                if (reported.getOrDefault(cause.node(), Set.of()).contains(cause.kind())) {
                    return true;
                }
            }
            return false;
        });
    }

    public List<Located> findings(Set<Kind> kinds) {
        return select(findings, kinds).toList();
    }

    private static Stream<Located> select(List<Located> findings, Set<Kind> kinds) {
        return findings.stream().filter(located -> kinds.contains(located.finding().kind()));
    }

    private void analyze(SourceFile source, Set<MethodDeclaration> roots) {
        // Одно и то же место проходится несколько раз (ветка finally, лямбда) - находка нужна одна
        Set<String> seen = new HashSet<>();
        analyzeBodies(source, source.nodesOf(MethodDeclaration.class), roots, seen);
        analyzeBodies(source, source.nodesOf(ConstructorDeclaration.class), roots, seen);
    }

    private void analyzeBodies(
            SourceFile source,
            List<? extends CallableDeclaration<?>> callables,
            Set<MethodDeclaration> roots,
            Set<String> seen) {
        for (CallableDeclaration<?> callable : callables) {
            if (roots != null && callable instanceof MethodDeclaration m && !roots.contains(m)) {
                continue;
            }
            // В тестах null передают нарочно, проверяя поведение
            if (TestClasses.isInside(callable)) {
                continue;
            }
            FlowInterpreter interpreter = new FlowInterpreter(this, true, smt);
            AnalysisRun.visit(callable);
            try {
                interpreter.run(callable, Map.of());
            } catch (RuntimeException exception) {
                // Конструкция, которую интерпретатор не понял: по этому методу находок не будет
                AnalysisRun.failed(callable);
                continue;
            }
            for (Finding finding : interpreter.findings()) {
                String key = finding.kind() + "@"
                        + finding.node().getRange().map(Object::toString).orElse("");
                if (seen.add(key)) {
                    findings.add(new Located(source, finding));
                }
            }
        }
    }

    @Override
    public MethodDeclaration accessorTarget(MethodCallExpr call) {
        // Не запускаем решатель типов повторно для каждого вызова без аргументов.
        return callGraph.targetsOf(call).size() == 1 ? targetOf(call).orElse(null) : null;
    }

    @Override
    public Optional<FlowSummary> summaryOf(MethodCallExpr call) {
        Optional<FlowSummary> known = resolved.get(call);
        if (known != null) {
            return known;
        }
        Optional<MethodDeclaration> target = targetOf(call);
        if (target.isPresent() && inProgress.contains(target.get())) {
            markCycle(target.get());
            return Optional.of(FlowSummary.unknown());
        }
        Optional<FlowSummary> summary = target.map(this::summary);
        // Аннотация - обещание автора, она важнее того, что видно в теле, и действует для переопределяемых методов
        if (annotatedMethods.contains(call.getNameAsString())) {
            FlowValue annotated = Types.declaration(call)
                    .map(this::annotatedReturn)
                    .orElseGet(() -> target.map(this::annotatedReturn).orElse(null));
            if (annotated != null) {
                annotations.put(call, annotated);
                summary = Optional.of(summary.orElseGet(FlowSummary::unknown).withReturned(annotated));
            }
        }
        resolved.put(call, summary);
        return summary;
    }

    @Override
    public Optional<FlowSummary> summaryOf(MethodCallExpr call, FlowState state) {
        MethodDeclaration actual = dispatch(call, state);
        if (actual == null) {
            return summaryOf(call);
        }
        FlowSummary value = summary(actual);
        FlowValue annotation = annotatedReturn(actual);
        return Optional.of(annotation == null ? value : value.withReturned(annotation));
    }

    @Override
    public boolean asyncBoundary(MethodCallExpr site, FlowState state) {
        if (site.getScope().isEmpty()) {
            return false;
        }
        MethodDeclaration method = dispatch(site, state);
        if (method == null) {
            method = targetOf(site).orElse(null);
        }
        return method != null
                && TransactionScopes.isAsync(method)
                && TransactionScopes.throughProxy(site, method)
                && (callGraph.isInjected(site)
                        || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                                && ru.akvine.zond.rules.support.SpringBeans.isBean(owner));
    }

    // Динамическая цель зависит от пути. Кэш по одному вызову здесь использовать нельзя.
    private MethodDeclaration dispatch(MethodCallExpr call, FlowState state) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        String receiver = FlowInterpreter.heapName(call.getScope().get(), state);
        String type = receiver == null ? null : state.heap.runtimeType(receiver);
        if (type == null && callGraph.targetsOf(call).size() > 1) {
            type = allocations.runtimeType(call.getScope().get());
        }
        if (type == null) {
            return null;
        }
        MethodDeclaration selected = null;
        for (MethodDeclaration candidate : callGraph.targetsOf(call)) {
            if (!(candidate.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                    || !type.equals(owner.getNameAsString())
                    || candidate.getBody().isEmpty()
                    || candidate.getParameters().size() != call.getArguments().size()
                    || candidate.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
                continue;
            }
            if (selected != null) {
                return null;
            }
            selected = candidate;
        }
        return selected;
    }

    @Override
    public boolean isUsuallyUnchecked(MethodCallExpr call) {
        List<MethodDeclaration> targets = callGraph.targetsOf(call);
        return targets.size() == 1 && usuallyUnchecked.computeIfAbsent(targets.get(0), this::computeUsuallyUnchecked);
    }

    // Вызовов достаточно, чтобы судить о соглашении, и почти ни один не сравнивает результат с null
    private boolean computeUsuallyUnchecked(MethodDeclaration method) {
        List<CallGraph.Call> calls = callGraph.callsTo(method);
        if (calls.size() < MIN_CALLS_FOR_CONVENTION) {
            return false;
        }
        long checked =
                calls.stream().filter(call -> isCheckedForNull(call.site())).count();
        return checked * CHECKED_SHARE_DIVISOR < calls.size();
    }

    // current() != null, Element e = current(); if (e == null) ..., Optional.ofNullable(current())
    private boolean isCheckedForNull(MethodCallExpr site) {
        Node parent = site.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof BinaryExpr comparison && isNullComparison(comparison)) {
            return true;
        }
        if (parent instanceof MethodCallExpr wrapper && NULL_AWARE_WRAPPERS.contains(wrapper.getNameAsString())) {
            return true;
        }
        String variable = parent instanceof VariableDeclarator declarator
                ? declarator.getNameAsString()
                : parent instanceof AssignExpr assignment
                                && assignment.getTarget().isNameExpr()
                        ? assignment.getTarget().asNameExpr().getNameAsString()
                        : null;
        if (variable == null) {
            return false;
        }
        return Nodes.enclosingCallable(site).stream()
                .flatMap(callable -> callable.findAll(BinaryExpr.class).stream())
                .filter(this::isNullComparison)
                .anyMatch(comparison -> comparison.getLeft().toString().equals(variable)
                        || comparison.getRight().toString().equals(variable));
    }

    private boolean isNullComparison(BinaryExpr comparison) {
        return (comparison.getOperator() == BinaryExpr.Operator.EQUALS
                        || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                && (comparison.getLeft().isNullLiteralExpr()
                        || comparison.getRight().isNullLiteralExpr());
    }

    /**
     * @return что обещает аннотация метода о его результате; null, если аннотации нет
     */
    private FlowValue annotatedReturn(MethodDeclaration method) {
        for (AnnotationExpr annotation : method.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (NULLABLE_ANNOTATIONS.contains(name)) {
                return FlowValue.maybeNull("метод помечен @Nullable", method);
            }
            if (NON_NULL_ANNOTATIONS.contains(name)) {
                return FlowValue.notNull("метод помечен @NonNull", method);
            }
        }
        return null;
    }

    private int cost(MethodDeclaration target) {
        BlockStmt body = target.getBody().orElse(null);
        if (body == null) {
            return 3;
        }
        if (body.getStatements().size() == 1
                && body.getStatement(0).isReturnStmt()
                && body.findAll(MethodCallExpr.class).size() <= 1) {
            return 1;
        }
        if (body.getStatements().size() > 12
                || body.findFirst(
                                com.github.javaparser.ast.stmt.Statement.class,
                                s -> s.isForStmt()
                                        || s.isForEachStmt()
                                        || s.isDoStmt()
                                        || s.isWhileStmt()
                                        || s.isSwitchStmt())
                        .isPresent()) {
            return 3;
        }
        return 2;
    }

    @Override
    public Optional<Specialization> specialize(
            MethodCallExpr call,
            FlowSummary base,
            List<FlowValue> arguments,
            FlowState state,
            Function<Expression, SmtFormula.Term> expression) {
        MethodDeclaration target = dispatch(call, state);
        if (target == null) {
            target = targetOf(call).orElse(null);
        }
        if (target == null) {
            return Optional.empty();
        }
        if (active.contains(target)) {
            interruptedSpecializations++;
            return Optional.empty();
        }
        CallContext input = CallContext.capture(call, target, arguments, state, expression);
        if (input.empty()) {
            return Optional.empty();
        }
        // Полная сводка для тех же аргументов и состояния кучи не зависит от того,
        // сколько осталось до лимита у нового вызывающего метода. Чтение не углубляет стек.
        Map<CallContext, Specialization> cache = contexts.computeIfAbsent(target, ignored -> new HashMap<>());
        Specialization result = cache.get(input);
        if (result == null) {
            int cost = costs.computeIfAbsent(target, this::cost);
            if (active.size() >= MAX_FORWARDING_DEPTH || activeCost + cost > MAX_SPECIALIZATION_COST) {
                interruptedSpecializations++;
                AnalysisRun.limit(target, "Глубина межпроцедурного анализа");
                return Optional.empty();
            }
            if (contextCount >= contextLimit
                    || cache.size() >= MAX_CONTEXTS_PER_METHOD && !reserveLeafContext(target, cost)) {
                interruptedSpecializations++;
                AnalysisRun.limit(target, "Лимит контекстов вызова");
                return Optional.empty();
            }
            active.add(target);
            activeCost += cost;
            AnalysisRun.visit(target);
            contextCount++;
            int interruptionsBefore = interruptedSpecializations;
            try {
                FlowInterpreter interpreter = new FlowInterpreter(this, true, smt);
                FlowSummary summary = interpreter.run(target, input.parameters(), input);
                List<Finding> errors = interpreter.findings().stream()
                        .filter(this::isCallError)
                        .toList();
                result = new Specialization(summary, errors);
                if (interruptionsBefore == interruptedSpecializations) {
                    cache.put(input, result);
                }
            } catch (RuntimeException exception) {
                interruptedSpecializations++;
                // Частичная сводка не должна заменять результат обычного разбора.
                AnalysisRun.limit(target, "Не удалось уточнить сводку вызова");
                return Optional.empty();
            } finally {
                activeCost -= cost;
                active.remove(target);
            }
        }
        // Контракт задаётся объявлением в месте вызова. У двух интерфейсов он может различаться
        // даже при общей реализации, поэтому накладываем его после чтения из кэша.
        FlowSummary specific = result.summary();
        FlowValue returned = recursive.contains(target)
                        && base.returned().numeric()
                        && !specific.returned().isBounded()
                ? base.returned()
                : base.returned().origin() instanceof MethodDeclaration
                        ? base.returned()
                        : annotations.getOrDefault(call, specific.returned());
        FlowSummary adjusted = new FlowSummary(
                returned,
                specific.dereferencedParams(),
                specific.nonNullAfterCall(),
                specific.neverReturns(),
                specific.mutatesFields(),
                base.resultForNullParam(),
                base.nonNullIfArgument(),
                specific.boundsAfterCall(),
                specific.contract());
        return Optional.of(new Specialization(adjusted, result.errors()));
    }

    /**
     * У коротких методов без вызовов других методов проекта число входов может
     * расти с числом индексов в цикле. Допускаем точные сводки сверх локальной
     * квоты только за счёт общего бюджета. Для них доступна максимум его восьмая часть.
     */
    private boolean reserveLeafContext(MethodDeclaration target, int cost) {
        if (cost > 2 || sharedLeafContexts >= contextLimit / 8 || !callGraph.callsFrom(target).isEmpty()) {
            return false;
        }
        sharedLeafContexts++;
        AnalysisRun.of(target).ifPresent(run -> run.count("Контексты из общего бюджета для конечных методов"));
        return true;
    }

    // Константное условие внутри вызова часто означает нормальный выбор ветки по аргументу.
    private boolean isCallError(Finding finding) {
        return switch (finding.kind()) {
            case DIVISION_BY_ZERO, NON_FINITE_ARITHMETIC, NULL_DEREFERENCE, EMPTY_OPTIONAL -> true;
            case NULL_ARGUMENT, INDEX_OUT_OF_BOUNDS -> finding.confidence() == Confidence.CONFIRMED;
            default -> false;
        };
    }

    @Override
    public GeneratedMapping mapping(String owner, String name) {
        ClassOrInterfaceDeclaration mapper = classes.find(owner).orElse(null);
        if (mapper == null || !mapper.isInterface() || !Annotations.has(mapper, "Mapper")) {
            return null;
        }
        List<MethodDeclaration> methods = DeclaredMembers.of(mapper).methods(name);
        return methods.size() == 1 ? GeneratedMapping.of(mapper, methods.getFirst(), classes) : null;
    }

    @Override
    public Optional<FieldDeclaration> field(String type, String property) {
        return classes.find(type).flatMap(owner -> FlowFields.declaration(owner, property));
    }

    // Только однозначные конструкторы без делегирования и побочных вызовов.
    @Override
    public Map<String, Integer> constructorFields(ObjectCreationExpr creation) {
        if (creation.getArguments().isEmpty()
                || creation.getAnonymousClassBody().isPresent()) {
            return Map.of();
        }
        ClassOrInterfaceDeclaration owner =
                classes.find(creation.getType().getNameAsString()).orElse(null);
        if (owner == null) {
            return Map.of();
        }
        if (owner.getConstructors().isEmpty()
                && Annotations.hasAny(owner, Set.of("AllArgsConstructor", "RequiredArgsConstructor", "Value"))) {
            boolean all = Annotations.hasAny(owner, Set.of("AllArgsConstructor", "Value"));
            Map<String, Integer> fields = new HashMap<>();
            for (FieldDeclaration field : owner.getFields()) {
                if (field.isStatic()) {
                    continue;
                }
                if (field.isVolatile()) {
                    return Map.of();
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    if (field.isFinal() && variable.getInitializer().isPresent()) {
                        continue;
                    }
                    if (all
                            || (field.isFinal() || Annotations.has(field, "NonNull"))
                                    && variable.getInitializer().isEmpty()) {
                        fields.put(variable.getNameAsString(), fields.size());
                    }
                }
            }
            return fields.size() == creation.getArguments().size() ? Map.copyOf(fields) : Map.of();
        }
        List<ConstructorDeclaration> candidates = owner.getConstructors().stream()
                .filter(c -> c.getParameters().size() == creation.getArguments().size())
                .toList();
        if (candidates.size() != 1) {
            return Map.of();
        }
        ConstructorDeclaration constructor = candidates.getFirst();
        Map<String, Integer> bindings = new HashMap<>();
        for (Statement statement : constructor.getBody().getStatements()) {
            if (!statement.isExpressionStmt()
                    || !(statement.asExpressionStmt().getExpression() instanceof AssignExpr a)
                    || a.getOperator() != AssignExpr.Operator.ASSIGN
                    || !a.getTarget().isFieldAccessExpr()
                    || !a.getTarget().asFieldAccessExpr().getScope().isThisExpr()
                    || !a.getValue().isNameExpr()) {
                return Map.of();
            }
            String field = a.getTarget().asFieldAccessExpr().getNameAsString();
            FieldDeclaration member = FlowFields.declaration(owner, field).orElse(null);
            Parameter param = constructor
                    .getParameterByName(a.getValue().asNameExpr().getNameAsString())
                    .orElse(null);
            if (member == null
                    || member.isStatic()
                    || member.isVolatile()
                    || param == null
                    || param.isVarArgs()
                    || !member.getElementType().equals(param.getType())) {
                return Map.of();
            }
            bindings.put(field, constructor.getParameters().indexOf(param));
        }
        return Map.copyOf(bindings);
    }

    @Override
    public Optional<ClassOrInterfaceDeclaration> dto(String name) {
        return classes.find(name);
    }

    @Override
    public Optional<ClassOrInterfaceDeclaration> builderOwner(String name) {
        return classes.find(name)
                .filter(t -> Annotations.hasAny(t, Set.of("Builder", "SuperBuilder")))
                .filter(t -> DeclaredMembers.of(t).methods("builder").isEmpty()
                        && t.getConstructors().isEmpty())
                .filter(t -> t.getMembers().stream()
                        .noneMatch(m -> m instanceof ClassOrInterfaceDeclaration nested
                                && nested.getNameAsString().endsWith("Builder")));
    }

    @Override
    public boolean hasDirectCaller(MethodDeclaration method) {
        return callGraph.callsTo(method).stream().anyMatch(c -> !TransactionScopes.throughProxy(c.site(), method));
    }

    private Optional<MethodDeclaration> targetOf(MethodCallExpr call) {
        return targets.computeIfAbsent(call, site -> {
            List<MethodDeclaration> candidates = callGraph.targetsOf(site);
            if (candidates.size() != 1) {
                return Optional.empty();
            }
            MethodDeclaration target = candidates.getFirst();
            if (target.getParameters().size() != site.getArguments().size()
                    || target.getParameters().stream().anyMatch(Parameter::isVarArgs)
                    || target.getBody().isEmpty()
                    || !isFinalBehavior(target, site)) {
                return Optional.empty();
            }
            return Optional.of(target);
        });
    }

    // Сводка верна, только если при вызове выполнится именно это тело: метод нельзя переопределить
    // либо в проекте нет другого метода с тем же именем и числом параметров. Метод, угаданный по имени среди
    // нескольких одноименных, мог оказаться чужим: threadPool.info(name).getMax() - не getMax() другого класса
    private boolean isFinalBehavior(MethodDeclaration method, MethodCallExpr call) {
        if (method.isPrivate() || callGraph.isInjected(call)) {
            return true;
        }
        boolean unique = signatures.getOrDefault(signature(method), 0) == 1;
        if (!unique && !callGraph.isExact(call)) {
            return false;
        }
        if (method.isStatic() || method.isFinal()) {
            return true;
        }
        Optional<TypeDeclaration<?>> type =
                method.findAncestor(TypeDeclaration.class).map(found -> (TypeDeclaration<?>) found);
        boolean isFinalType = type.isPresent()
                && (type.get().isRecordDeclaration()
                        || type.get() instanceof EnumDeclaration enumeration
                                && !isOverriddenByConstant(enumeration, method)
                        || type.get() instanceof ClassOrInterfaceDeclaration declaration && declaration.isFinal());
        return isFinalType || unique;
    }

    // LOGSDB { public boolean isStrictColumnar() { return true; } }: у константы перечисления свое тело метода
    private boolean isOverriddenByConstant(EnumDeclaration enumeration, MethodDeclaration method) {
        return enumeration.getEntries().stream()
                .flatMap(constant -> constant.getClassBody().stream())
                .anyMatch(member -> member instanceof MethodDeclaration other
                        && other.getNameAsString().equals(method.getNameAsString())
                        && other.getParameters().size()
                                == method.getParameters().size());
    }

    private String signature(MethodDeclaration method) {
        return method.getNameAsString() + "/" + method.getParameters().size();
    }

    private final Set<MethodDeclaration> recursive = Collections.newSetFromMap(new IdentityHashMap<>());

    private final java.util.Deque<MethodDeclaration> summaryStack = new java.util.ArrayDeque<>();

    private void markCycle(MethodDeclaration entry) {
        for (MethodDeclaration method : summaryStack) {
            recursive.add(method);
            if (method == entry) {
                break;
            }
        }
    }

    private FlowSummary summary(MethodDeclaration method) {
        FlowSummary known = summaries.get(method);
        if (known != null) {
            return known;
        }
        // Рекурсия: пока метод разбирается, о нем ничего не известно
        if (!inProgress.add(method)) {
            markCycle(method);
            return FlowSummary.unknown();
        }
        summaryStack.push(method);
        AnalysisRun.visit(method);
        FlowSummary summary;
        try {
            summary = compute(method);
            if (recursive.contains(method)) {
                FlowValue value = RecursiveReturns.solve(method, this::targetOf);
                if (value != null) {
                    summary = summary.withReturned(value);
                }
            }
        } catch (RuntimeException exception) {
            AnalysisRun.limit(method, "Не удалось построить сводку метода");
            summary = FlowSummary.unknown();
        } finally {
            summaryStack.pop();
            inProgress.remove(method);
        }
        summaries.put(method, summary);
        return summary;
    }

    private FlowSummary compute(MethodDeclaration method) {
        if (persisted != null) {
            FlowSummary cached = persisted.reuse(method);
            if (cached != null) {
                return cached;
            }
        }
        FlowSummary base = new FlowInterpreter(this, false, smt).run(method, Map.of());
        if (base.returned().isNullish() && method.getParameters().size() <= MAX_CHECKED_PARAMETERS) {
            base = base.withNonNullIfArgument(nonNullIfArgument(method));
        }
        boolean isCheck = BOOLEAN_TYPE.equals(method.getType().asString())
                && method.getParameters().size() <= MAX_CHECKED_PARAMETERS;
        if (!isCheck) {
            return base;
        }

        // Метод-проверка вида isBlank(x): узнаем, что он вернет, если параметр равен null
        Map<Integer, Boolean> resultForNull = new HashMap<>();
        for (int index = 0; index < method.getParameters().size(); index++) {
            Parameter parameter = method.getParameter(index);
            if (parameter.getType().isPrimitiveType()) {
                continue;
            }
            FlowValue returned = new FlowInterpreter(this, false, smt)
                    .run(method, FlowInterpreter.nullParameter(index, parameter))
                    .returned();
            if (returned.isConstant(1) || returned.isConstant(0)) {
                resultForNull.put(index, returned.isConstant(1));
            }
        }
        return base.withResultForNullParam(resultForNull);
    }

    // getString(String key, @CheckForNull String def): с непустым def метод null не возвращает
    private Set<Integer> nonNullIfArgument(MethodDeclaration method) {
        Set<Integer> parameters = new HashSet<>();
        for (int index = 0; index < method.getParameters().size(); index++) {
            Parameter parameter = method.getParameter(index);
            if (parameter.getType().isPrimitiveType()) {
                continue;
            }
            FlowValue returned = new FlowInterpreter(this, false, smt)
                    .run(method, FlowInterpreter.nonNullParameter(index, parameter))
                    .returned();
            if (!returned.isNullish()) {
                parameters.add(index);
            }
        }
        return Set.copyOf(parameters);
    }
}
