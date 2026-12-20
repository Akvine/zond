package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.Expression;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import ru.akvine.zond.models.AnalysisRun;

/** Один ленивый нативный контекст на анализ группы файлов. Сводки и уточнения делят бюджет метода. */
final class SmtSession implements AutoCloseable {
    private static final int CACHE_LIMIT = 2048;
    private static final System.Logger LOG = System.getLogger(SmtSession.class.getName());
    private final SmtOptions options;
    private final Supplier<SmtBackend> factory;
    private final boolean useExamples;
    private final Map<Query, Proof> cache = new HashMap<>();
    private final Map<Expression, Verdict> integerProbes = new IdentityHashMap<>();
    private final Map<Expression, Verdict> floatingProbes = new IdentityHashMap<>();
    private final Map<CallableDeclaration<?>, Integer> used = new IdentityHashMap<>();
    private SmtBackend backend;
    private boolean disabled;

    public SmtSession(SmtOptions options) {
        this(options, () -> new Z3Backend(options), true);
    }

    public SmtSession(SmtOptions options, Supplier<SmtBackend> factory) {
        this(options, factory, false);
    }

    private SmtSession(SmtOptions options, Supplier<SmtBackend> factory, boolean useExamples) {
        this.useExamples = useExamples;
        this.options = options;
        this.factory = factory;
        disabled = !options.enabled() || options.maxQueriesPerMethod() == 0;
    }

    public boolean enabled() {
        return !disabled;
    }

    public Verdict violation(CallableDeclaration<?> method, Expression expr, boolean floating) {
        // Проба заново строит путь от параметров метода без подстановок из места вызова.
        if (disabled) {
            return Verdict.UNKNOWN;
        }
        Map<Expression, Verdict> probes = floating ? floatingProbes : integerProbes;
        if (probes.containsKey(expr)) {
            return probes.get(expr);
        }
        int count = used.getOrDefault(method, 0);
        if (count >= options.maxQueriesPerMethod()) {
            AnalysisRun.limit(method, "Лимит запросов SMT");
            return Verdict.UNKNOWN;
        }
        try {
            if (backend == null) {
                backend = factory.get();
            }
            if (backend instanceof Z3Backend z3) {
                z3.budget(floating ? 60 : 30, count, options.maxQueriesPerMethod());
                TheoryProbe probe = z3.probe();
                Verdict verdict = probe.violation(method, expr, floating);
                if (probe.queried()) {
                    used.put(method, count + 1);
                    AnalysisRun.of(method).ifPresent(r -> r.count("Запросы SMT"));
                }
                if (probe.incomplete()) {
                    AnalysisRun.limit(method, probe.constructionLimit()
                            ? "Лимит построения формулы теории SMT" : "SMT не завершил проверку теории");
                }
                if (probe.refinements() > 0) {
                    AnalysisRun.of(method).ifPresent(r -> r.count("Запросы с уточнением CEGAR"));
                }
                if (!probe.incomplete() && canCache()) {
                    probes.put(expr, verdict);
                }
                return verdict;
            }
        } catch (RuntimeException | LinkageError failure) {
            AnalysisRun.limit(method, "Не удалось выполнить проверку теории SMT");
            if (backend == null || failure instanceof LinkageError) {
                disabled = true;
                LOG.log(System.Logger.Level.WARNING, "SMT недоступен. Анализ продолжен без Z3", failure);
            } else {
                LOG.log(System.Logger.Level.DEBUG, "Теория SMT недоступна", failure);
            }
        }
        return Verdict.UNKNOWN;
    }

    public Proof prove(CallableDeclaration<?> method, FlowState state, Fact goal) {
        if (disabled || goal == null) {
            return Proof.UNKNOWN;
        }
        List<Fact> relevant = state.smt.relevant(goal);
        // Простые границы уже проверены интерпретатором. Нужна символьная связь.
        if (!goal.complex()
                && relevant.stream().noneMatch(f -> f.complex() || f.inputs().size() > 1)) {
            return Proof.UNKNOWN;
        }
        // Иначе противоречивое условие на постороннем аргументе делает путь недостижимым,
        // но проекция только на делитель всё равно даёт ложное доказательство ошибки.
        // Z3Backend отложит независимые ограничения до проверки модели.
        List<Fact> path = state.smt.facts();
        Map<Input, IntegralRange> domains = new HashMap<>();
        for (Input input : goal.inputs()) {
            addDomain(domains, input, state);
        }
        int cost = goal.cost();
        for (Fact fact : path) {
            if ((cost += fact.cost()) > 256) {
                AnalysisRun.limit(method, "Размер формулы SMT");
                return Proof.UNKNOWN;
            }
            for (Input input : fact.inputs()) {
                if (!domains.containsKey(input)) {
                    addDomain(domains, input, state);
                }
            }
        }
        if (domains.size() > 16 || domains.containsValue(null)) {
            AnalysisRun.limit(method, "Область значений SMT");
            return Proof.UNKNOWN;
        }
        Query query = new Query(path, Map.copyOf(domains), goal.condition());
        Proof cached = cache.get(query);
        if (cached != null) {
            return cached;
        }
        ProofCache disk = options.cache()
                ? AnalysisRun.of(method)
                        .filter(r -> r.store.enabled())
                        .map(r -> new ProofCache(r, query, options.counterexamples()))
                        .orElse(null)
                : null;
        if (disk != null) {
            Proof prior = disk.read();
            if (prior != null && (!options.counterexamples() || SmtWitness.verifies(query, prior))) {
                if (canCache()) {
                    cache.put(query, prior);
                }
                return prior;
            }
        }
        if (useExamples) {
            Proof decision = new SmtExamples(query).classify().orElse(null);
            if (decision != null) {
                Proof result = options.counterexamples() ? decision : new Proof(decision.verdict(), Map.of());
                if (canCache()) {
                    cache.put(query, result);
                }
                AnalysisRun.of(method).ifPresent(run -> run.count(decision.verdict() == Verdict.UNKNOWN
                        ? "Условия с двумя достижимыми исходами" : "Доказано по ограничениям пути"));
                return result;
            }
        }
        int count = used.getOrDefault(method, 0);
        if (count >= options.maxQueriesPerMethod()) {
            AnalysisRun.limit(method, "Лимит запросов SMT");
            return Proof.UNKNOWN;
        }
        used.put(method, count + 1);
        try {
            if (backend == null) {
                backend = factory.get();
            }
            if (backend instanceof Z3Backend z3) {
                z3.budget(cost, count, options.maxQueriesPerMethod());
            }
            int before = backend instanceof Z3Backend z3 ? z3.refinements() : 0;
            int learned = backend instanceof Z3Backend z3 ? z3.interpolants() : 0;
            int reused = backend instanceof Z3Backend z3 ? z3.reused() : 0;
            Proof result = backend.classify(query);
            if (options.counterexamples() && result.verdict() != Verdict.UNKNOWN && !SmtWitness.verifies(query, result)) {
                AnalysisRun.limit(method, "Модель SMT не воспроизвелась в арифметике JVM");
                return Proof.UNKNOWN;
            }
            AnalysisRun.of(method).ifPresent(r -> {
                r.count("Запросы SMT");
                if (backend instanceof Z3Backend z3 && z3.refinements() > before) {
                    r.count("Запросы с уточнением CEGAR");
                }
                if (backend instanceof Z3Backend z3 && z3.coreSize() > 0) {
                    r.count("Запросы с выделенным ядром UNSAT");
                }
                if (backend instanceof Z3Backend z3 && z3.interpolants() > learned) {
                    r.count("Построено интерполянтов SMT");
                }
                if (backend instanceof Z3Backend z3 && z3.reused() > reused) {
                    r.count("Запросы с интерполянтами SMT");
                }
            });
            if (disk != null && backend instanceof Z3Backend && result.verdict() != Verdict.UNKNOWN) {
                disk.write(result);
            }
            if (backend instanceof Z3Backend z3 && z3.incomplete()) {
                AnalysisRun.limit(method, "SMT не завершил проверку");
            } else if (canCache()) {
                cache.put(query, result);
            }
            return result;
        } catch (RuntimeException | LinkageError failure) {
            disabled = true;
            AnalysisRun.limit(method, "Не удалось выполнить запрос SMT");
            LOG.log(
                    System.Logger.Level.WARNING,
                    "SMT отключён до конца сканирования. Анализ продолжен без Z3. " + failure);
            return Proof.UNKNOWN;
        }
    }

    private static void addDomain(Map<Input, IntegralRange> domains, Input input, FlowState state) {
        domains.put(input, input.domain(state));
        if (input.kind() == Kind.LENGTH) {
            FlowValue value = state.get(input.name());
            if (value != null && value.isNull()) {
                // На альтернативной ветви длина может не вычисляться. Нужна проверка
                // определённости именно в месте чтения, а не запрет всего пути.
                Input reference = new Input(input.name(), Kind.NULLNESS);
                domains.put(reference, reference.domain(state));
            }
        }
    }

    private boolean canCache() {
        return options.cache() && cache.size() + integerProbes.size() + floatingProbes.size() < CACHE_LIMIT;
    }

    @Override
    public void close() {
        disabled = true;
        cache.clear();
        integerProbes.clear();
        floatingProbes.clear();
        used.clear();
        if (backend == null) {
            return;
        }
        try {
            backend.close();
        } catch (RuntimeException | LinkageError failure) {
            LOG.log(System.Logger.Level.WARNING, "Ошибка при освобождении контекста Z3. " + failure);
        } finally {
            backend = null;
        }
    }
}
