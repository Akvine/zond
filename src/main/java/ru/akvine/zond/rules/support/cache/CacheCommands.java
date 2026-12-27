package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** Внутриметодный индекс императивных команд. Не смешивает команды из разных лямбд и исключающих ветвей. */
public record CacheCommands(MethodDeclaration method, List<CacheAccess> actions) {
    private static final Set<String> OPERATIONS = Set.of("get", "getIfPresent", "set", "setIfAbsent",
            "setIfPresent", "getAndSet", "put", "putIfAbsent", "evict", "evictIfPresent", "delete",
            "unlink", "invalidate", "clear", "invalidateAll", "expire", "expireAt", "multi", "exec", "watch",
            "unwatch", "discard", "increment", "decrement", "getAndDelete", "execute", "compareAndDelete");
    private static final int MAX_COMMANDS = 192;

    public static List<CacheCommands> of(Review scan) {
        return scan.context().indexes().module(Index.class, () -> new Index(scan)).groups;
    }

    public Stream<CacheAccess> matching(String... names) {
        return actions.stream().filter(access -> Evidence.named(access.site(), names));
    }

    public boolean atomic(CacheAccess first, CacheAccess last) {
        return matching("multi").anyMatch(begin -> begin.sameStore(first)
                && Evidence.before(begin.site(), first.site())
                && !Branches.isConditionalBefore(begin.site(), first.site())
                && matching("exec").anyMatch(end -> end.sameStore(last) && Evidence.before(last.site(), end.site())
                && !Branches.isConditionalBefore(end.site(), last.site())
                && matching("discard", "exec").noneMatch(interruption -> interruption.sameStore(begin)
                && Evidence.between(begin.site(), interruption.site(), end.site()))));
    }

    public boolean watched(CacheAccess read, CacheAccess write) {
        return matching("watch").anyMatch(watch -> watch.sameEntry(read) && Evidence.before(watch.site(), read.site())
                && !Branches.isConditionalBefore(watch.site(), read.site()) && atomic(write, write)
                && matching("unwatch", "discard", "exec").noneMatch(reset -> reset.sameStore(read)
                && Evidence.between(watch.site(), reset.site(), write.site())));
    }

    public static final class Index {
        private final List<CacheCommands> groups;

        private Index(Review scan) {
            if (ProjectWords.of(scan.context().sources()).stream().noneMatch(CacheAccess::supported)) {
                groups = List.of();
                return;
            }
            Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<CacheCommands> values = new ArrayList<>();
            scan.calls("opsForValue", "expireAt", "expire", "setIfAbsent", "getIfPresent", "getCache",
                            "set", "put", "evict", "evictIfPresent", "delete", "invalidate", "putIfAbsent")
                    .filter(call -> call.getScope().isPresent())
                    .map(Evidence::method).flatMap(java.util.Optional::stream)
                    .filter(seen::add).filter(method -> !TestClasses.isInside(method))
                    .forEach(method -> collect(method, values));
            groups = List.copyOf(values);
        }

        private void collect(MethodDeclaration method, List<CacheCommands> values) {
            List<CacheAccess> accesses = new ArrayList<>();
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (accesses.size() >= MAX_COMMANDS) {
                    return;
                }
                if (OPERATIONS.contains(call.getNameAsString()) && !Nodes.isInNestedScope(call, method)
                        && !ConstantValues.isUnreachable(call, method)) {
                    CacheAccess.of(call).ifPresent(accesses::add);
                }
            }
            if (!accesses.isEmpty()) {
                values.add(new CacheCommands(method, List.copyOf(accesses)));
            }
        }
    }
}
