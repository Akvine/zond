package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Запросы в терминах параметров метода. При подстановке во внешнем вызове учитываются условия обоих путей. */
public final class ReadSummaries {
    public static final int CALL_DEPTH = 4;
    private final CallGraph graph;
    private final ProjectClasses classes;
    private final RepositoryBindings repositories;
    private final ReadChanges changes;
    private final Map<MethodDeclaration, Map<Integer, List<ReadUse>>> reads = new IdentityHashMap<>();

    private final ReadCache cache;

    public ReadSummaries(CallGraph graph, ProjectClasses classes, ReadChanges changes, ReadCache cache) {
        this.cache = cache;
        this.changes = changes;
        this.graph = graph;
        this.classes = classes;
        repositories = new RepositoryBindings(classes);
    }

    public List<ReadUse> readsOf(MethodDeclaration method, int depth) {
        Map<Integer, List<ReadUse>> levels = reads.computeIfAbsent(method, ignored -> new HashMap<>());
        List<ReadUse> known = levels.get(depth);
        if (known != null) {
            return known;
        }
        Map<MethodCallExpr, List<ReadUse>> uses = new IdentityHashMap<>();
        List<MethodCallExpr> calls = new ArrayList<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (Nodes.invocationOwner(call).orElse(null) != method || CodeContexts.isDeferred(call)) {
                continue;
            }
            calls.add(call);
            List<ReadUse> current = usesAt(call, method, depth);
            if (!current.isEmpty()) {
                uses.put(call, current);
            }
        }
        List<ReadUse> values = combine(method, uses, calls);
        levels.put(depth, values);
        return values;
    }

    /** Проверяем записи до и после чтения отдельно. Направление имеет значение для вызывающего метода. */
    public List<ReadUse> combine(MethodDeclaration method, Map<MethodCallExpr, List<ReadUse>> uses,
                                 List<MethodCallExpr> calls) {
        if (uses.isEmpty()) {
            return List.of();
        }
        calls.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        Map<MethodCallExpr, ReadConditions> skips = new IdentityHashMap<>();
        Map<MethodCallExpr, ReadConditions> after = new IdentityHashMap<>();
        ReadConditions suffix = ReadConditions.ALWAYS;
        for (MethodCallExpr call : calls.reversed()) {
            if (uses.containsKey(call)) {
                after.put(call, suffix);
            }
            if (changes.writes(call, CALL_DEPTH)) {
                ReadConditions skip = ReadConditions.at(call, ReadUse.naming(method)).withoutWrite();
                skips.put(call, skip);
                suffix = suffix.and(skip);
            }
        }
        Map<ReadUse.Key, ReadUse> result = new LinkedHashMap<>();
        ReadConditions prefix = ReadConditions.ALWAYS;
        for (MethodCallExpr call : calls) {
            for (ReadUse use : uses.getOrDefault(call, List.of())) {
                result.merge(use.key(), use.between(prefix, after.get(call)), ReadUse::alternative);
            }
            prefix = prefix.and(skips.getOrDefault(call, ReadConditions.ALWAYS));
        }
        return List.copyOf(result.values());
    }

    public List<ReadUse> usesAt(MethodCallExpr site, MethodDeclaration summary, int depth) {
        ReadSource source = ReadSource.direct(site, graph, classes, cache).orElse(null);
        List<ReadUse> direct = source == null ? List.of()
                : ReadUse.reads(site, source, summary, repositories);
        // Внутри DAO запрос к соседнему методу может быть только частью работы. В сводке сохраняем и сам SQL.
        if (depth == 0 || !direct.isEmpty() && summary == null) {
            return direct;
        }
        MethodDeclaration target = null;
        for (MethodDeclaration candidate : graph.targetsOf(site)) {
            if (candidate.getBody().isPresent()) {
                if (target != null) {
                    return direct;
                }
                target = candidate;
            }
        }
        if (target == null || target.getParameters().size() != site.getArguments().size()) {
            return direct;
        }
        ReadCache.Mode mode = cache.mode(site, target);
        if (mode == ReadCache.Mode.REUSABLE || ReadSource.restricted(target)) {
            return List.of();
        }
        List<ReadUse> nested = readsOf(target, depth - 1);
        if (nested.isEmpty()) {
            return direct;
        }
        Map<ReadUse.Key, ReadUse> found = new LinkedHashMap<>();
        for (ReadUse use : direct) {
            found.put(use.key(), use);
        }
        ReadConditions outer = ReadConditions.at(site, ReadUse.naming(summary));
        for (ReadUse use : nested) {
            ReadUse active = mode == ReadCache.Mode.CONDITIONAL ? use.withConditionalCache() : use;
            active.bind(site, target, summary, outer)
                    .ifPresent(bound -> found.merge(bound.key(), bound, ReadUse::alternative));
        }
        return List.copyOf(found.values());
    }
}
