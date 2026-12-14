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
    private final Map<Query, Proof> cache = new HashMap<>();
    private final Map<Expression, Verdict> probes = new IdentityHashMap<>();
    private final Map<CallableDeclaration<?>, Integer> used = new IdentityHashMap<>();
    private SmtBackend backend;
    private boolean disabled;

    public SmtSession(SmtOptions options) {
        this(options, () -> new Z3Backend(options));
    }

    public SmtSession(SmtOptions options, Supplier<SmtBackend> factory) {
        this.options = options;
        this.factory = factory;
        disabled = !options.enabled() || options.maxQueriesPerMethod() == 0;
    }

    public boolean enabled() {
        return !disabled;
    }

    public Verdict violation(CallableDeclaration<?> method, Expression expr, boolean floating) {
        // Проба заново строит путь от параметров метода без подстановок из места вызова.
        if (probes.containsKey(expr)) {
            return probes.get(expr);
        }
        int count = used.getOrDefault(method, 0);
        if (disabled) {
            return Verdict.UNKNOWN;
        }
        if (count >= options.maxQueriesPerMethod()) {
            AnalysisRun.limit(method, "Лимит запросов SMT");
            return Verdict.UNKNOWN;
        }
        used.put(method, count + 1);
        try {
            if (backend == null) {
                backend = factory.get();
            }
            if (backend instanceof Z3Backend z3) {
                z3.budget(floating ? 60 : 30, count, options.maxQueriesPerMethod());
                AnalysisRun.of(method).ifPresent(r -> r.count("Запросы SMT"));
                TheoryProbe probe = z3.probe();
                Verdict verdict = probe.violation(method, expr, floating);
                if (probe.refinements() > 0) {
                    AnalysisRun.of(method).ifPresent(r -> r.count("Запросы с уточнением CEGAR"));
                }
                if (options.cache() && probes.size() + cache.size() < CACHE_LIMIT) {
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
            domains.put(input, input.domain(state));
        }
        int cost = goal.cost();
        for (Fact fact : path) {
            if ((cost += fact.cost()) > 256) {
                AnalysisRun.limit(method, "Размер формулы SMT");
                return Proof.UNKNOWN;
            }
            for (Input input : fact.inputs()) {
                if (!domains.containsKey(input)) {
                    domains.put(input, input.domain(state));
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
                if (cache.size() + probes.size() < CACHE_LIMIT) {
                    cache.put(query, prior);
                }
                return prior;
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
            } else if (options.cache() && cache.size() + probes.size() < CACHE_LIMIT) {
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

    @Override
    public void close() {
        disabled = true;
        cache.clear();
        probes.clear();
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
