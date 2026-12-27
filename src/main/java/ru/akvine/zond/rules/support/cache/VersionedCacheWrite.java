package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public record VersionedCacheWrite(CacheCommands commands, CacheAccess read, IfStmt guard, CacheAccess write) {
    private static final Set<String> VERSIONS = Set.of("version", "getVersion", "revision", "getRevision",
            "sequence", "getSequence", "generation", "getGeneration");
    private static final Set<BinaryExpr.Operator> ORDER = Set.of(BinaryExpr.Operator.LESS,
            BinaryExpr.Operator.LESS_EQUALS, BinaryExpr.Operator.GREATER, BinaryExpr.Operator.GREATER_EQUALS);

    public static List<VersionedCacheWrite> of(Review scan) {
        return scan.context().indexes().module(Index.class, () -> new Index(scan)).writes;
    }

    public boolean atomic() {
        if (read.redis()) {
            return commands.watched(read, write);
        }
        SynchronizedStmt lock = read.site().findAncestor(SynchronizedStmt.class).orElse(null);
        return commands.method().isSynchronized() || lock != null && Nodes.isInside(write.site(), lock)
                || CodeContexts.isUnderExplicitLock(read.site()) && CodeContexts.isUnderExplicitLock(write.site());
    }

    public static final class Index {
        private final List<VersionedCacheWrite> writes = new ArrayList<>();

        private Index(Review scan) {
            for (CacheCommands commands : CacheCommands.of(scan)) {
                commands.matching("get", "getIfPresent")
                        .filter(read -> read.site().getArguments().size() == 1
                                || read.site().getArguments().size() == 2 && read.site().getArgument(1).isClassExpr())
                        .forEach(read -> collect(commands, read));
            }
        }

        private void collect(CacheCommands commands, CacheAccess read) {
            VariableDeclarator previous = Evidence.assigned(read.site()).orElse(null);
            if (previous == null) {
                return;
            }
            List<IfStmt> gates = commands.method().findAll(IfStmt.class, guard ->
                    Evidence.before(read.site(), guard) && !Nodes.isInNestedScope(guard, commands.method())
                            && guard.getCondition().findFirst(BinaryExpr.class, comparison ->
                            ORDER.contains(comparison.getOperator()) && versionOf(comparison, previous)).isPresent());
            if (gates.isEmpty()) {
                return;
            }
            for (CacheAccess write : commands.matching("put", "set", "setIfPresent").toList()) {
                if (write.site().getArguments().size() < 2 || !read.sameEntry(write)
                        || !Evidence.before(read.site(), write.site())) {
                    continue;
                }
                Expression next = write.site().getArgument(1);
                for (IfStmt guard : gates) {
                    if (controls(guard, write.site()) && nextVersion(guard, next)) {
                        writes.add(new VersionedCacheWrite(commands, read, guard, write));
                        break;
                    }
                }
            }
        }

        private boolean controls(IfStmt guard, MethodCallExpr write) {
            if (Nodes.isInside(write, guard) && !Nodes.isInside(write, guard.getCondition())) {
                return true;
            }
            return Evidence.before(guard, write) && (guard.getThenStmt().findFirst(ReturnStmt.class).isPresent()
                    || guard.getThenStmt().findFirst(ThrowStmt.class).isPresent());
        }

        private boolean versionOf(Expression comparison, VariableDeclarator previous) {
            return comparison.findFirst(MethodCallExpr.class, call -> VERSIONS.contains(call.getNameAsString())
                    && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == previous).isPresent();
        }

        private boolean nextVersion(IfStmt guard, Expression next) {
            return guard.getCondition().findFirst(MethodCallExpr.class, call -> VERSIONS.contains(call.getNameAsString())
                    && call.getScope().filter(scope -> CacheAccess.sameKey(next, scope)).isPresent()).isPresent();
        }
    }
}
