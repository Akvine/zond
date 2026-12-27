package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.CacheFacts.Entry;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.cache.CacheOperations.Operation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связывает загрузку из хранилища с изменением в том же модуле. На каждый менеджер и область своя пара. */
public final class CacheDataFlows {
    private static final Set<String> INVALIDATE = Set.of("evict", "invalidate", "evictIfPresent",
            "invalidateAll", "clear", "put", "delete", "remove", "publishEvent", "afterCommit");
    private final List<Change> changes = new ArrayList<>();

    public enum Update {
        PRESENT, ABSENT, UNKNOWN
    }

    public record Read(Entry entry, MethodCallExpr call, CacheInputs dependencies) {
        public boolean usesLoadedKey() {
            return entry.key().bindings().stream()
                    .allMatch(binding -> dependencies.positions().contains(binding.position()));
        }
    }

    public record Change(Read read, MethodDeclaration method, MethodCallExpr write, Update update) {
        public List<Violation.Step> path(Review scan) {
            if (!scan.explainPaths()) {
                return List.of();
            }
            return List.of(scan.step(read.call(), "Чтение из хранилища", 0),
                    scan.step(write, "Изменение данных в " + method.getNameAsString(), 1),
                    scan.step(read.entry().annotation(), "Заполнение кеша " + read.entry().region().name(), 0));
        }
    }

    public static List<Change> changes(Review scan) {
        return scan.context().indexes().module(CacheDataFlows.class, () -> new CacheDataFlows(scan)).changes;
    }

    private CacheDataFlows(Review scan) {
        Map<CacheRepository, List<Read>> reads = new LinkedHashMap<>();
        for (Entry entry : CacheFacts.entries(scan, CacheOperations.READ)) {
            if (!entry.unconditional() || entry.method().getBody().isEmpty()) {
                continue;
            }
            CacheInputs dependencies = CacheInputs.of(scan, entry.method());
            for (MethodCallExpr call : dependencies.loads()) {
                CacheRepository.of(call, scan.classes()).ifPresent(repository ->
                        reads.computeIfAbsent(repository, ignored -> new ArrayList<>())
                                .add(new Read(entry, call, dependencies)));
            }
        }
        if (reads.isEmpty()) {
            return;
        }
        CacheOperations cache = CacheOperations.of(scan);
        SpringConditions conditions = SpringConditions.of(scan.context());
        for (ClassOrInterfaceDeclaration type : scan.classes().all()) {
            if (TestClasses.isInside(type) || conditions.match(type) == SpringConditions.Match.NO) {
                continue;
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (method.isPrivate() || method.isStatic() || method.getBody().isEmpty()
                        || cache.of(method).isEmpty() && !CacheRepository.candidate(method)
                        || conditions.match(method) == SpringConditions.Match.NO || TestClasses.isInside(method)) {
                    continue;
                }
                List<MethodCallExpr> work = CacheWork.calls(scan, method);
                for (MethodCallExpr call : work) {
                    if (!CacheRepository.isWrite(call)) {
                        continue;
                    }
                    CacheRepository store = CacheRepository.of(call, scan.classes()).orElse(null);
                    for (Read read : reads.getOrDefault(store, List.of())) {
                        if (method != read.entry().method()) {
                            Update update = update(read.entry(), cache.of(method), work);
                            changes.add(new Change(read, method, call, update));
                        }
                    }
                }
            }
        }
    }

    private Update update(Entry read, List<Operation> operations, List<MethodCallExpr> work) {
        boolean unknown = false;
        for (Operation op : operations) {
            if (op.kind().equals(CacheOperations.READ) || !op.active()) {
                continue;
            }
            if (!op.resolved()) {
                unknown = true;
            } else if (op.regions().contains(read.region())) {
                CacheKey.Match match = op.allEntries() ? CacheKey.Match.SAME : CacheKey.of(op).compare(read.key());
                if (match == CacheKey.Match.SAME && !op.conditional()
                        && (op.unless().isEmpty() || op.unless().equalsIgnoreCase("false"))) {
                    return Update.PRESENT;
                }
                unknown |= match != CacheKey.Match.DIFFERENT;
            }
        }
        return unknown || work.stream().anyMatch(this::manual) ? Update.UNKNOWN : Update.ABSENT;
    }

    private boolean manual(MethodCallExpr call) {
        if (!INVALIDATE.contains(call.getNameAsString())) {
            return false;
        }
        String type = Evidence.receiverType(call);
        return type.contains("Cache") || type.contains("Redis") || type.contains("EventPublisher")
                || Evidence.named(call, "afterCommit", "publishEvent")
                || call.getScope().filter(scope -> scope.isMethodCallExpr()
                && Evidence.named(scope.asMethodCallExpr(), "getCache", "opsForValue")).isPresent();
    }
}
