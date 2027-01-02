package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.IndexProfile;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

/**
 * Граф вызовов между методами проекта: кто кого вызывает, в том числе из другого класса и файла.
 * <p>
 * Вызов сопоставляется с методом через решатель типов. Если разрешить его не удалось, метод ищется по именам:
 * в своем классе либо в классе, которым объявлена переменная-получатель. Вызов метода интерфейса
 * или абстрактного класса ведет ко всем его реализациям в проекте.
 */
public final class CallGraph {
    // Узлы дерева сравниваются по содержимому, а два одинаковых по тексту метода - разные методы
    private final Map<MethodCallExpr, List<MethodDeclaration>> targetsBySite = new IdentityHashMap<>();
    private final Map<MethodCallExpr, MethodDeclaration> contracts = new IdentityHashMap<>();
    private final Map<MethodDeclaration, List<Call>> outgoing = new IdentityHashMap<>();
    private final Map<MethodDeclaration, List<Call>> incoming = new IdentityHashMap<>();

    private final Map<MethodDeclaration, List<Call>> testIncoming = new IdentityHashMap<>();
    // У инициализатора нет вызывающего MethodDeclaration. Такой вход нельзя игнорировать при доказательстве
    // свойства для всех вызовов метода по его входящим рёбрам.
    private final Map<MethodDeclaration, List<Initialization>> initializerCalls = new IdentityHashMap<>();
    private final Set<MethodDeclaration> testMethods = Collections.newSetFromMap(new IdentityHashMap<>());

    // Файл и позиция объявления -> метод: по ним находим свой узел для метода, который нашел решатель
    private final Map<String, MethodDeclaration> byLocation = new HashMap<>();
    private final ProjectClasses classes;
    private final List<SourceFile> sources;
    private final SourceIndexes.Slot<TransactionCallbacks> templateCallbacks = new SourceIndexes.Slot<>();
    private final SpringBeans.Factories factories;
    private final Map<MethodCallExpr, Optional<BeanAcquisition.Binding>> acquisitions =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<String, List<MethodDeclaration>> byTypeName = new HashMap<>();
    private final Set<String> methodNames = new HashSet<>();
    // Имя метода -> сколько параметров бывает у методов проекта с таким именем
    private final Map<String, Set<Integer>> parameterCounts = new HashMap<>();
    // Методы с переменным числом параметров: add(Object... items) принимает сколько угодно аргументов
    private final Set<String> varArgsNames = new HashSet<>();

    // Вызовы, для которых нашелся метод проекта
    private final Set<MethodCallExpr> linkedSites = Collections.newSetFromMap(new IdentityHashMap<>());
    // Вызовы, цель которых определена разрешением типов: в них анализ уверен
    private final Set<MethodCallExpr> injectedSites = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<MethodCallExpr> concreteSites = Collections.newSetFromMap(new IdentityHashMap<>());

    /** Единственный адресат подтверждён выделением объекта, включая возврат из фабрики. */
    public boolean hasConcreteReceiver(MethodCallExpr site) {
        return concreteSites.contains(site) && targetsOf(site).size() == 1;
    }

    public boolean isInjected(MethodCallExpr site) {
        return injectedSites.contains(site);
    }

    private final Set<MethodCallExpr> exactSites = Collections.newSetFromMap(new IdentityHashMap<>());

    // Граф нужен нескольким правилам подряд на одном и том же списке файлов - строим его один раз на сканирование
    private static final PerSources<CallGraph> CACHE = new PerSources<>();
    private static final int MAX_RECEIVER_DEPTH = 10;
    private final OperationIndex operations = new OperationIndex(this);
    private final SpringContexts contexts = new SpringContexts(operations);
    private PendingCalls pending;
    private volatile boolean complete;

    /**
     * @param site   место вызова
     * @param caller метод, в котором стоит вызов
     * @param target вызванный метод
     */
    public record Call(MethodCallExpr site, MethodDeclaration caller, MethodDeclaration target) implements Invocation {}

    public record Initialization(MethodCallExpr site, Node caller, MethodDeclaration target) implements Invocation {}

    public sealed interface Invocation permits Call, Initialization {
        public MethodCallExpr site();
        public Node caller();
        public MethodDeclaration target();
    }

    /** Включает входы из конструкторов, инициализаторов, полей и констант перечислений. */
    @FunctionalInterface
    public interface Invocations {
        public List<Invocation> uniqueCallsTo(MethodDeclaration target);
    }

    public static Invocations invocations(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        return target -> graph.invocationsTo(sources, target, false);
    }

    public static Invocations unambiguousInvocations(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        return target -> graph.invocationsTo(sources, target, true);
    }

    /** Вызовы абстрактного контракта, для которого реализацию генерирует библиотека. */
    public static Invocations contractInvocations(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        return target -> graph.contractCallsTo(sources, target);
    }

    /** Для обратного поиска достаточно разрешить перегрузки и реализации только у нужных имён. */
    @FunctionalInterface
    public interface Incoming {
        public List<Call> uniqueCallsTo(MethodDeclaration target);
    }

    public static Incoming incoming(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        return target -> graph.uniqueCallsTo(sources, target, false);
    }

    /** Для универсальной проверки одного неоднозначного ребра достаточно, чтобы отказаться от вывода. */
    public static Incoming unambiguousIncoming(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        return target -> graph.uniqueCallsTo(sources, target, true);
    }

    public static CallGraph of(List<SourceFile> sources) {
        CallGraph graph = CACHE.get(sources, CallGraph::new);
        graph.complete(sources);
        return graph;
    }

    public List<SourceFile> sources() {
        return sources;
    }

    public ProjectClasses classes() {
        return classes;
    }

    public Optional<BeanAcquisition.Binding> acquisition(MethodCallExpr site) {
        if (!BeanAcquisition.lookup(site)) {
            return Optional.empty();
        }
        Optional<BeanAcquisition.Binding> cached = acquisitions.get(site);
        if (cached != null) {
            return cached;
        }
        Optional<BeanAcquisition.Binding> found = Optional.ofNullable(BeanAcquisition.resolve(site, classes, factories));
        acquisitions.putIfAbsent(site, found);
        return found;
    }

    /** Инициализаторы прототипов исполняются при каждом запросе, даже если получатель ленивый. */
    public List<MethodDeclaration> repeatedTargets(MethodCallExpr site) {
        List<MethodDeclaration> targets = targetsOf(site);
        if (!BeanAcquisition.lookup(site)) {
            return targets;
        }
        BeanAcquisition.Binding binding = acquisition(site).orElse(null);
        if (binding == null || binding.repeated().isEmpty()) {
            return targets;
        }
        if (targets.isEmpty()) {
            return binding.repeated();
        }
        List<MethodDeclaration> result = new ArrayList<>(binding.repeated());
        result.addAll(targets);
        return result;
    }

    public OperationIndex operations() {
        return operations;
    }

    public SpringContexts contexts() {
        return contexts;
    }

    public TransactionCallbacks templateCallbacks() {
        return templateCallbacks.get("TransactionCallbacks", () -> new TransactionCallbacks(sources, this, classes));
    }

    private CallGraph(List<SourceFile> sources) {
        this.sources = List.copyOf(sources);
        classes = ProjectClasses.of(sources);
        factories = new SpringBeans.Factories(classes);
        for (SourceFile source : sources) {
            index(source);
        }
    }

    // Частичный граф не передаём другим правилам. Они получают полный граф после достройки под тем же монитором.
    private synchronized List<Call> uniqueCallsTo(List<SourceFile> sources, MethodDeclaration target,
                                                  boolean requireAll) {
        resolveIncoming(sources, target);
        List<Call> calls = callsTo(target);
        List<Call> unique = calls.stream().filter(call -> targetsOf(call.site()).size() == 1
                && targetsOf(call.site()).getFirst() == target).toList();
        return requireAll && (unique.size() != calls.size() || hasInitializerCall(target)) ? List.of() : unique;
    }

    public synchronized List<Invocation> contractCallsTo(List<SourceFile> sources, MethodDeclaration target) {
        resolveIncoming(sources, target);
        List<Call> calls = callsTo(target);
        if (calls.stream().anyMatch(call -> contracts.get(call.site()) != target)) {
            return List.of();
        }
        List<Initialization> initializers = initializerCalls.getOrDefault(target, List.of());
        if (initializers.isEmpty()) {
            return List.copyOf(calls);
        }
        if (initializers.stream().anyMatch(call -> contracts.get(call.site()) != target)) {
            return List.of();
        }
        List<Invocation> result = new ArrayList<>(calls.size() + initializers.size());
        result.addAll(calls);
        result.addAll(initializers);
        return result;
    }

    public synchronized void resolveIncoming(List<SourceFile> sources, MethodDeclaration target) {
        if (!complete) {
            if (pending == null) {
                pending = new PendingCalls();
                candidates(sources, pending::add);
            }
            pending.resolve(target.getNameAsString(), this::link);
        }
    }

    public synchronized List<Invocation> invocationsTo(List<SourceFile> sources, MethodDeclaration target,
                                                        boolean requireAll) {
        List<Call> unique = uniqueCallsTo(sources, target, false);
        if (requireAll && unique.size() != callsTo(target).size()) {
            return List.of();
        }
        List<Initialization> initializers = initializerCalls.getOrDefault(target, List.of());
        if (initializers.isEmpty()) {
            return List.copyOf(unique);
        }
        List<Invocation> result = new ArrayList<>(unique);
        for (Initialization call : initializers) {
            List<MethodDeclaration> targets = targetsOf(call.site());
            if (targets.size() == 1 && targets.getFirst() == target) {
                result.add(call);
            } else if (requireAll) {
                return List.of();
            }
        }
        return List.copyOf(result);
    }

    private void complete(List<SourceFile> sources) {
        if (complete) {
            return;
        }
        long start = System.nanoTime();
        synchronized (this) {
            if (complete) {
                IndexProfile.waited("CallGraph.edges", start);
                return;
            }
            IndexProfile.build("CallGraph.edges", () -> {
                finish(sources);
                return this;
            });
        }
    }

    private void finish(List<SourceFile> sources) {
        if (pending == null) {
            candidates(sources, this::link);
        } else {
            pending.finish(this::link, outgoing);
            pending = null;
        }
        complete = true;
    }

    public void candidates(List<SourceFile> sources, Consumer<PendingCalls.Candidate> consumer) {
        for (SourceFile source : sources) {
            boolean tests = ExecutionSources.test(source);
            for (MethodCallExpr site : source.nodesOf(MethodCallExpr.class)) {
                if (!mayBeProjectMethod(site)) {
                    continue;
                }
                Node owner = Nodes.invocationOwner(site).orElse(null);
                if (owner == null) {
                    continue;
                }
                boolean testing = owner instanceof MethodDeclaration method ? testMethods.contains(method)
                        : tests || enclosingType(owner).filter(TestClasses::isTestClass).isPresent();
                consumer.accept(new PendingCalls.Candidate(owner, site, testing));
            }
        }
    }

    public static final class PendingCalls {
        public record Candidate(Node owner, MethodCallExpr site, boolean testing) {}

        private final Map<String, List<Candidate>> byName = new HashMap<>();
        private final Map<MethodCallExpr, Integer> order = new IdentityHashMap<>();

        public void add(Candidate candidate) {
            MethodCallExpr site = candidate.site();
            byName.computeIfAbsent(site.getNameAsString(), ignored -> new ArrayList<>()).add(candidate);
            order.put(site, order.size());
        }

        public void resolve(String name, Consumer<Candidate> link) {
            List<Candidate> group = byName.remove(name);
            if (group != null) {
                group.forEach(link);
            }
        }

        public void finish(Consumer<Candidate> link, Map<MethodDeclaration, List<Call>> outgoing) {
            for (List<Candidate> group : byName.values()) {
                group.forEach(link);
            }
            // Все входящие рёбра одного метода создаются вместе. Исходящие возвращаем в исходный порядок AST.
            Comparator<Call> byPosition = Comparator.comparingInt(call -> order.get(call.site()));
            outgoing.values().forEach(calls -> calls.sort(byPosition));
        }
    }

    /**
     * @return вызовы методов проекта, сделанные из метода
     */
    public List<Call> callsFrom(MethodDeclaration method) {
        return outgoing.getOrDefault(method, List.of());
    }

    /**
     * @return места в проекте, из которых вызывается метод
     */
    public List<Call> callsTo(MethodDeclaration method) {
        return testMethods.contains(method) ? testCallsTo(method) : incoming.getOrDefault(method, List.of());
    }

    /** Вызовы из тестов используются как свидетельство использования API, а не как условие его работы. */
    public List<Call> testCallsTo(MethodDeclaration method) {
        return testIncoming.getOrDefault(method, List.of());
    }

    public boolean hasInitializerCall(MethodDeclaration method) {
        return initializerCalls.containsKey(method);
    }

    public boolean testMethod(MethodDeclaration method) {
        return testMethods.contains(method);
    }

    /**
     * Все методы, из которых по графу достижима хотя бы одна цель, включая сами цели.
     * Разные реализации и структурно одинаковые объявления остаются разными узлами.
     * Это фильтр для дальнейшего анализа, достижимость конкретного пути проверяет правило.
     */
    public Set<MethodDeclaration> callersReaching(Collection<MethodDeclaration> goals) {
        return callersReaching(goals, edge -> true);
    }

    /** Оставляет только рёбра, по которым конкретный интерпретатор может перенести состояние. */
    public Set<MethodDeclaration> callersReaching(Collection<MethodDeclaration> goals, Predicate<Call> traversable) {
        Set<MethodDeclaration> reachable = Collections.newSetFromMap(new IdentityHashMap<>());
        reachable.addAll(goals);
        ArrayDeque<MethodDeclaration> pending = new ArrayDeque<>(reachable);
        while (!pending.isEmpty()) {
            for (Call call : callsTo(pending.removeFirst())) {
                if (traversable.test(call) && reachable.add(call.caller())) {
                    pending.addLast(call.caller());
                }
            }
        }
        return Collections.unmodifiableSet(reachable);
    }

    /**
     * @return методы проекта, на которые приходится вызов; пусто для вызова метода JDK или библиотеки
     */
    public List<MethodDeclaration> targetsOf(MethodCallExpr call) {
        return targetsBySite.getOrDefault(call, List.of());
    }

    /** Единственное статическое объявление, включая методы интерфейса без тела. */
    public Optional<MethodDeclaration> declarationOf(MethodCallExpr site) {
        return Optional.ofNullable(contracts.get(site));
    }

    /**
     * @return true, если метод, на который приходится вызов, найден по типам, а не угадан по именам
     */
    public boolean isExact(MethodCallExpr site) {
        return exactSites.contains(site) && targetsOf(site).size() <= 1;
    }

    /**
     * @return true, если вызов сопоставлен с методом проекта
     */
    public boolean isLinked(MethodCallExpr site) {
        return linkedSites.contains(site);
    }

    /**
     * @return true, если в проекте объявлен метод с таким именем
     */
    public boolean hasMethodNamed(String name) {
        return methodNames.contains(name);
    }

    private void index(SourceFile source) {
        boolean tests = ExecutionSources.test(source);
        for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
            if (tests || TestClasses.isTestClass(type)) {
                testMethods.addAll(type.getMethods());
            }
            for (MethodDeclaration method : type.getMethods()) {
                methodNames.add(method.getNameAsString());
                parameterCounts
                        .computeIfAbsent(method.getNameAsString(), name -> new HashSet<>())
                        .add(method.getParameters().size());
                if (method.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
                    varArgsNames.add(method.getNameAsString());
                }
                byTypeName
                        .computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>())
                        .add(method);
                MethodCalls.location(method).ifPresent(location -> byLocation.put(location, method));
            }
        }
    }

    public void link(PendingCalls.Candidate candidate) {
        MethodCallExpr site = candidate.site();
        boolean testing = candidate.testing();
        if (testing && TestDoubles.simulated(site)) {
            return;
        }
        List<MethodDeclaration> declared = visible(resolve(site, testing, 0), testing);
        if (declared.isEmpty()) {
            MethodDeclaration functional = FunctionalDispatch.invocation(site, classes);
            if (functional != null && (testing || !testMethods.contains(functional))) {
                declared = List.of(functional);
                concreteSites.add(site);
                exactSites.add(site);
            }
        }
        if (!declared.isEmpty()) {
            linkedSites.add(site);
        }
        List<MethodDeclaration> targets = visible(withImplementations(site, declared, concreteSites), testing);
        if (declared.size() == 1
                && declared.getFirst().getBody().isEmpty()
                && site.getScope().isPresent()
                && !targets.isEmpty()) {
            Optional<MethodDeclaration> bean =
                    SpringBeans.select(site.getScope().get(), targets, classes, factories);
            if (bean.isPresent()) {
                injectedSites.add(site);
                targets = List.of(bean.get());
            } else {
                targets = SpringBeans.available(site.getScope().orElseThrow(), targets, classes, factories);
            }
        }
        if (declared.size() == 1) {
            contracts.put(site, declared.getFirst());
        }
        if (!targets.isEmpty()) {
            targetsBySite.put(site, List.copyOf(targets));
        }
        if (!(candidate.owner() instanceof MethodDeclaration caller)) {
            if (!testing) {
                if (declared.size() == 1 && declared.getFirst().getBody().isEmpty() && targets.isEmpty()) {
                    MethodDeclaration contract = declared.getFirst();
                    initializerCalls.computeIfAbsent(contract, key -> new ArrayList<>(1))
                            .add(new Initialization(site, candidate.owner(), contract));
                }
                for (MethodDeclaration target : targets) {
                    initializerCalls.computeIfAbsent(target, key -> new ArrayList<>(1))
                            .add(new Initialization(site, candidate.owner(), target));
                }
            }
            return;
        }
        Map<MethodDeclaration, List<Call>> callers = testing ? testIncoming : incoming;
        for (MethodDeclaration target : targets) {
            Call call = new Call(site, caller, target);
            outgoing.computeIfAbsent(caller, method -> new ArrayList<>()).add(call);
            callers.computeIfAbsent(target, method -> new ArrayList<>()).add(call);
        }
        // Метод без тела - запрос репозитория Spring Data, метод клиента - сам никого не вызывает, но знать,
        // откуда вызывают его, нужно: исходящих вызовов у него нет, входящие записываются на него самого
        for (MethodDeclaration target : declared) {
            if (target.getBody().isEmpty()) {
                callers.computeIfAbsent(target, method -> new ArrayList<>())
                        .add(new Call(site, caller, target));
            }
        }
    }

    private List<MethodDeclaration> visible(List<MethodDeclaration> methods, boolean testing) {
        if (testing || testMethods.isEmpty() || methods.isEmpty()) {
            return methods;
        }
        for (MethodDeclaration method : methods) {
            if (testMethods.contains(method)) {
                return methods.stream().filter(target -> !testMethods.contains(target)).toList();
            }
        }
        return methods;
    }

    private boolean mayBeProjectMethod(MethodCallExpr site) {
        String name = site.getNameAsString();
        return methodNames.contains(name)
                && (varArgsNames.contains(name)
                        || parameterCounts
                                .get(name)
                                .contains(site.getArguments().size()));
    }

    private List<MethodDeclaration> resolve(MethodCallExpr site, boolean testing, int depth) {
        Optional<MethodDeclaration> declared = Types.declaration(site);
        if (declared.isPresent()) {
            Optional<MethodDeclaration> resolved =
                    declared.flatMap(MethodCalls::location).map(byLocation::get);
            if (resolved.isPresent()) {
                exactSites.add(site);
            }
            return resolved.stream().toList();
        }
        return Types.isLibraryCall(site) ? List.of() : resolveByNames(site, testing, depth);
    }

    /**
     * Без решателя тип промежуточного результата берём из объявления вызываемого метода.
     * Импорты результата относятся к файлу фабрики. Состояние частично построенного графа
     * не используем, чтобы порядок запросов к incoming() не менял выбранную перегрузку.
     */
    private Optional<ClassOrInterfaceType> resultType(MethodCallExpr call, boolean testing, int depth) {
        if (depth >= MAX_RECEIVER_DEPTH) {
            return Optional.empty();
        }
        if (call.getNameAsString().equals("getBean")) {
            ClassOrInterfaceType service = BeanAcquisition.serviceClass(call, true);
            if (service != null) {
                return Optional.of(service);
            }
        }
        boolean explicit = mayBeProjectMethod(call);
        List<MethodDeclaration> candidates = explicit ? visible(resolve(call, testing, depth + 1), testing) : List.of();
        if (candidates.isEmpty()) {
            return generatedResult(call, testing, depth, explicit);
        }
        if (candidates.size() != 1) {
            return Optional.empty();
        }
        MethodDeclaration method = candidates.getFirst();
        Optional<ClassOrInterfaceType> result = method.getType().toClassOrInterfaceType();
        if (result.isEmpty() || result.get().getScope().isPresent()) {
            return result;
        }
        String name = result.get().getNameAsString();
        if (method.getTypeParameters().stream().anyMatch(type -> type.getNameAsString().equals(name))
                || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && owner.getTypeParameters().stream().anyMatch(type -> type.getNameAsString().equals(name))) {
            return Optional.empty();
        }
        return result;
    }

    private Optional<ClassOrInterfaceType> intermediateType(Expression value, boolean testing, int depth) {
        if (depth >= MAX_RECEIVER_DEPTH) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(value);
        if (scope instanceof MethodCallExpr call) {
            return resultType(call, testing, depth);
        }
        Optional<ClassOrInterfaceType> declared = receiverType(scope);
        if (declared.isPresent() || !scope.isFieldAccessExpr()) {
            return declared;
        }
        FieldAccessExpr field = scope.asFieldAccessExpr();
        return intermediateType(field.getScope(), testing, depth + 1)
                .flatMap(classes::resolveType)
                .flatMap(owner -> DeclaredMembers.of(owner).field(field.getNameAsString()))
                .flatMap(variable -> variable.getType().toClassOrInterfaceType());
    }

    private Optional<ClassOrInterfaceType> generatedResult(MethodCallExpr call, boolean testing, int depth,
                                                           boolean triedExplicit) {
        if (call.getScope().isEmpty() || call.getArguments().size() > 1) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        // При неудачном разрешении обычной цепочки не запускаем тот же поиск повторно.
        if (triedExplicit && scope.isMethodCallExpr()) {
            return Optional.empty();
        }
        Optional<ClassOrInterfaceType> type = intermediateType(scope, testing, depth + 1);
        TypeDeclaration<?> owner = type.flatMap(classes::resolveType).orElse(null);
        String name = call.getNameAsString();
        if (owner == null || DeclaredMembers.of(owner).methods(name).stream()
                .anyMatch(candidate -> ReturnContracts.accepts(candidate, call.getArguments().size()))) {
            return Optional.empty();
        }
        if (call.getArguments().size() == 1) {
            return LombokAccessors.of(owner).chainedSetter(name) ? type : Optional.empty();
        }
        if (owner.isRecordDeclaration()) {
            return owner.asRecordDeclaration().getParameters().stream()
                    .filter(parameter -> parameter.getNameAsString().equals(name)).findFirst()
                    .flatMap(parameter -> parameter.getType().toClassOrInterfaceType());
        }
        return LombokAccessors.of(owner).getter(name).flatMap(value -> value.toClassOrInterfaceType());
    }

    // Без решателя: load() и this.load() - метод своего класса, service.load() - метод класса, которым объявлен service
    private List<MethodDeclaration> resolveByNames(MethodCallExpr site, boolean testing, int depth) {
        Optional<Expression> scope = site.getScope().map(Nodes::unwrap);
        Optional<String> typeName;
        Optional<ClassOrInterfaceType> intermediate = Optional.empty();
        if (scope.isEmpty() || scope.get().isThisExpr()) {
            return resolveLexicalCall(site, testing);
        } else if (scope.get().isObjectCreationExpr()) {
            // new Helper().build(param): метод того класса, объект которого только что создан
            typeName = Optional.of(scope.get().asObjectCreationExpr().getType().getNameAsString());
        } else if (isTypeReference(scope.get())) {
            // Utils.build(param): статический метод класса проекта
            typeName = Optional.of(scope.get().asNameExpr().getNameAsString());
        } else if (scope.get().isMethodCallExpr() || scope.get().isFieldAccessExpr()) {
            intermediate = intermediateType(scope.get(), testing, depth);
            typeName = intermediate.map(ClassOrInterfaceType::getNameAsString).or(() -> LocalTypes.typeOf(scope.get()));
        } else {
            typeName = LocalTypes.typeOf(scope.get());
        }

        Optional<ClassOrInterfaceType> written = intermediate.or(() -> scope.flatMap(this::receiverType))
                .filter(type -> typeName.filter(type.getNameAsString()::equals).isPresent());
        if (written.isPresent()) {
            Optional<TypeDeclaration<?>> owner = classes.resolveType(written.get());
            if (owner.isPresent()) {
                return choose(site, owner.get(), VisibleMethods.of(owner.get(), site.getNameAsString()), testing);
            }
            if (explicitName(written.get()).isPresent()) {
                // Даже единственный Gateway в проекте может не иметь отношения к импортированному vendor.Gateway.
                return List.of();
            }
        }
        List<MethodDeclaration> candidates =
                typeName.map(name -> byTypeName.getOrDefault(name, List.of())).orElse(List.of()).stream()
                        .filter(method -> testing || !testMethods.contains(method))
                        .filter(method -> MethodCalls.matches(method, site))
                        .toList();
        if (candidates.size() > 1) {
            candidates = visibleFrom(site, candidates);
            // У статического вызова нет декларации переменной-получателя. Если класс определён
            // однозначно, применяем к его перегрузкам те же преобразования, что и у объекта.
            if (candidates.size() > 1 && candidates.getFirst().getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                    && candidates.stream().allMatch(method -> method.getParentNode().orElse(null) == owner)) {
                return choose(site, owner, candidates, testing);
            }
        }
        return MethodCalls.selectOverload(site, candidates).stream().toList();
    }

    private List<MethodDeclaration> resolveLexicalCall(MethodCallExpr site, boolean testing) {
        Optional<TypeDeclaration<?>> owner = enclosingType(site);
        String name = site.getNameAsString();
        while (owner.isPresent()) {
            List<MethodDeclaration> methods = VisibleMethods.of(owner.get(), name);
            if (!methods.isEmpty()) {
                return choose(site, owner.get(), methods, testing);
            }
            if (site.getScope().isPresent()) {
                return List.of();
            }
            owner = enclosingType(owner.get());
        }
        if (site.getScope().isPresent()) {
            return List.of();
        }
        return site.findCompilationUnit().map(unit -> importedMethods(unit, site, testing)).orElse(List.of());
    }

    // Одиночный import static приоритетнее группового. Сопоставлять по одному имени класса нельзя.
    private List<MethodDeclaration> importedMethods(CompilationUnit unit, MethodCallExpr site, boolean testing) {
        String name = site.getNameAsString();
        List<MethodDeclaration> candidates = new ArrayList<>();
        boolean explicit = false;
        for (ImportDeclaration item : unit.getImports()) {
            if (!item.isStatic()) {
                continue;
            }
            String owner;
            if (item.isAsterisk()) {
                if (explicit) {
                    continue;
                }
                owner = item.getNameAsString();
            } else {
                if (!item.getName().getIdentifier().equals(name) || item.getName().getQualifier().isEmpty()) {
                    continue;
                }
                if (!explicit) {
                    candidates.clear();
                    explicit = true;
                }
                owner = item.getName().getQualifier().get().asString();
            }
            String simple = owner.substring(owner.lastIndexOf('.') + 1);
            for (MethodDeclaration method : byTypeName.getOrDefault(simple, List.of())) {
                if (!method.isStatic() || method.isPrivate() || !method.getNameAsString().equals(name)
                        || enclosingType(method).flatMap(TypeDeclaration::getFullyQualifiedName)
                        .filter(owner::equals).isEmpty()) {
                    continue;
                }
                if (method.isPublic() || method.findCompilationUnit().map(this::packageOf)
                        .filter(packageOf(unit)::equals).isPresent()) {
                    candidates.add(method);
                }
            }
        }
        return choose(site, null, candidates, testing);
    }

    public List<MethodDeclaration> choose(MethodCallExpr site, TypeDeclaration<?> receiver,
                                          List<MethodDeclaration> methods, boolean testing) {
        List<MethodDeclaration> matching = methods.stream()
                .filter(method -> testing || !testMethods.contains(method))
                .filter(method -> MethodCalls.matches(method, site))
                .toList();
        if (receiver != null && matching.size() > 1) {
            Optional<MethodDeclaration> preferred = InvocationOverloads.select(site, receiver, matching);
            if (preferred.isPresent()) {
                return List.of(preferred.get());
            }
        }
        return MethodCalls.selectOverload(site, matching).stream().toList();
    }

    private Optional<ClassOrInterfaceType> receiverType(Expression scope) {
        if (scope.isObjectCreationExpr()) {
            return Optional.of(scope.asObjectCreationExpr().getType());
        }
        Node declaration = LocalTypes.findDeclaration(scope).orElse(null);
        if (declaration instanceof Parameter parameter && parameter.getType().isUnknownType()) {
            return ElementTypes.of(parameter).flatMap(type -> type.toClassOrInterfaceType());
        }
        if (declaration instanceof NodeWithType<?, ?> typed) {
            return typed.getType().toClassOrInterfaceType();
        }
        return Optional.empty();
    }

    private Optional<String> explicitName(ClassOrInterfaceType type) {
        if (type.getScope().isPresent()) {
            return Optional.of(type.getNameWithScope());
        }
        return type.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .filter(item -> !item.isAsterisk()
                        && !item.isStatic()
                        && item.getName().getIdentifier().equals(type.getNameAsString()))
                .map(item -> item.getNameAsString())
                .findFirst();
    }

    /**
     * Одноименные классы разных файлов: new Test().doSomething(...) - метод внутреннего класса Test этого же файла.
     * Простое имя типа ищется, как у компилятора: сначала свой файл, затем импорты, затем свой пакет
     */
    private List<MethodDeclaration> visibleFrom(MethodCallExpr site, List<MethodDeclaration> candidates) {
        Optional<CompilationUnit> unit = site.findCompilationUnit();
        if (unit.isEmpty()) {
            return candidates;
        }
        List<MethodDeclaration> sameFile = candidates.stream()
                .filter(method -> method.findCompilationUnit()
                        .filter(found -> found == unit.get())
                        .isPresent())
                .toList();
        if (!sameFile.isEmpty()) {
            return sameFile;
        }
        List<MethodDeclaration> imported = candidates.stream()
                .filter(method -> isImported(unit.get(), method))
                .toList();
        if (!imported.isEmpty()) {
            return imported;
        }
        String ownPackage = packageOf(unit.get());
        return candidates.stream()
                .filter(method -> method.findCompilationUnit()
                        .map(this::packageOf)
                        .filter(ownPackage::equals)
                        .isPresent())
                .toList();
    }

    // import org.demo.Helper; либо import org.demo.*;
    private boolean isImported(CompilationUnit unit, MethodDeclaration method) {
        Optional<String> type = enclosingType(method).flatMap(TypeDeclaration::getFullyQualifiedName);
        if (type.isEmpty()) {
            return false;
        }
        String owner =
                type.get().contains(".") ? type.get().substring(0, type.get().lastIndexOf('.')) : "";
        return unit.getImports().stream()
                .filter(declaration -> !declaration.isStatic())
                .anyMatch(declaration -> declaration.isAsterisk()
                        ? declaration.getNameAsString().equals(owner)
                        : declaration.getNameAsString().equals(type.get()));
    }

    private String packageOf(CompilationUnit unit) {
        return unit.getPackageDeclaration()
                .map(declaration -> declaration.getNameAsString())
                .orElse("");
    }

    // Имя с большой буквы, которое не объявлено переменной или полем, - имя класса проекта
    private boolean isTypeReference(Expression scope) {
        return scope.isNameExpr()
                && Character.isUpperCase(scope.asNameExpr().getNameAsString().charAt(0))
                && byTypeName.containsKey(scope.asNameExpr().getNameAsString())
                && LocalTypes.findDeclaration(scope).isEmpty();
    }

    // Вызов метода без тела (интерфейс, абстрактный класс) на деле попадает в одну из реализаций
    public List<MethodDeclaration> withImplementations(MethodCallExpr site, List<MethodDeclaration> targets) {
        return withImplementations(site, targets, null);
    }

    private List<MethodDeclaration> withImplementations(MethodCallExpr site, List<MethodDeclaration> targets,
                                                        Set<MethodCallExpr> concrete) {
        List<MethodDeclaration> result = new ArrayList<>();
        for (MethodDeclaration target : targets) {
            MethodDeclaration exact = ReceiverBinding.implementation(site.getScope().orElse(null), target, classes);
            if (exact == null && !target.isStatic() && !target.isPrivate() && site.getScope().isPresent()
                    && LocalTypes.initialExpression(site.getScope().get()) instanceof MethodCallExpr lookup
                    && lookup.getNameAsString().equals("getBean")) {
                BeanAcquisition.Binding binding = acquisition(lookup).orElse(null);
                if (binding != null) {
                    exact = ReceiverBinding.select(binding.owner(), target);
                }
            }
            if (exact != null) {
                if (targets.size() == 1 && concrete != null) {
                    concrete.add(site);
                }
                result.add(exact);
                continue;
            }
            if (target.getBody().isPresent()) {
                result.add(target);
                continue;
            }
            TypeDeclaration<?> declared = enclosingType(target).orElse(null);
            if (declared != null) {
                TypeDeclaration<?> receiver = receiverOf(site, declared);
                TypeDeclaration<?> original = patternSource(site);
                result.addAll(classes.hierarchy().implementations(receiver, target, original));
            }
        }
        return result;
    }

    /** В «listener instanceof InitializingBean bean» объект обязан удовлетворять обоим типам. */
    private TypeDeclaration<?> patternSource(MethodCallExpr site) {
        Expression scope = site.getScope().map(Nodes::unwrap).orElse(null);
        Expression original;
        if (scope != null && scope.isNameExpr()
                && LocalTypes.findDeclaration(scope).orElse(null) instanceof TypePatternExpr pattern
                && pattern.getParentNode().orElse(null) instanceof InstanceOfExpr test) {
            original = test.getExpression();
        } else if (scope != null && scope.isCastExpr()) {
            original = scope.asCastExpr().getExpression();
        } else {
            return null;
        }
        return receiverType(Nodes.unwrap(original)).flatMap(classes::resolveType).orElse(null);
    }

    public List<MethodDeclaration> overrides(MethodDeclaration method) {
        return visible(allOverrides(method), testMethods.contains(method));
    }

    private List<MethodDeclaration> allOverrides(MethodDeclaration method) {
        return enclosingType(method)
                .map(type -> classes.hierarchy().implementations(type, method)).orElse(List.of());
    }

    /** Переменная типа Child не может получить реализацию из соседней ветки общего интерфейса Parent. */
    public TypeDeclaration<?> receiverOf(MethodCallExpr site, TypeDeclaration<?> declared) {
        Expression scope = site.getScope().map(Nodes::unwrap).orElse(null);
        Optional<TypeDeclaration<?>> receiver = scope == null || scope.isThisExpr()
                ? enclosingType(site)
                : receiverType(scope).flatMap(classes::resolveType);
        if (receiver.isPresent() && receiver.get() != declared
                && ProjectDeclarations.of(receiver.get()).ancestors(receiver.get()).stream().anyMatch(type -> type == declared)) {
            return receiver.get();
        }
        return declared;
    }

    private Optional<TypeDeclaration<?>> enclosingType(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                return Optional.of(type);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }
}
